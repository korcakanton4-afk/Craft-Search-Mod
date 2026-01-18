package com.example.craftsearch;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.NbtComponent;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtString;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import org.lwjgl.glfw.GLFW;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

/**
 * CraftSearch (client-only) for Fabric 1.21.4
 *
 * Features:
 * - /craft search <Russian item name> with TAB suggestions (loaded from config/craftsearch/items.csv)
 * - Opens /recipes, flips pages, finds recipe by bloomycore:recipe_id, clicks item to open recipe
 * - /craft reload to reload items.csv
 * - Also includes: /craft id <recipe_id>, /craft scanall
 */
public class CraftSearchClient implements ClientModInitializer {

    private static final MinecraftClient MC = MinecraftClient.getInstance();

    // ====== Settings ======
    // Bigger number = slower page flips (more stable on laggy servers)
    private static final int ACTION_COOLDOWN_TICKS = 30;
    private static final int MAX_PAGES_SCANALL = 200; // safety
    // Search does not use a fixed page limit. It flips pages until a loop is detected.

    // GUI/NBT identifiers
    private static final String NEXT_PAGE_TEXT = "Следущая страница";
    private static final String PREV_PAGE_TEXT = "Предыдущая страница";
    private static final String RECIPE_ID_KEY = "bloomycore:recipe_id";
    private static final String RECIPE_SLOT_KEY = "bloomycore:recipe_slot";

    // items.csv location (produced by /craft scanall)
    private static final Path ITEMS_CSV_PATH = FabricLoader.getInstance()
        .getConfigDir()
        .resolve("craftsearch")
        .resolve("items.csv");

    // RU name -> recipe_id index
    private static final LinkedHashMap<String, String> ruNameToRecipeId = new LinkedHashMap<>(); // lower(ru) -> recipe_id
    private static final ArrayList<String> ruNamesForSuggestions = new ArrayList<>(); // original-case display names
    private static long itemsCsvLastModified = -1L;
    private static long indexLastLoadedAtMs = 0L;

    // Optional: recipe_id -> page (1-based) learned from /craft scanall.
    // Lets us choose the shortest direction (next/prev).
    private static final HashMap<String, Integer> recipeIdToPage = new HashMap<>();
    private static int totalPagesKnown = 0;

    // Keybind (like Inventory Profiles Next): reads key state directly even when GUI is open
    private static KeyBinding OPEN_RECIPE_KEY;
    private static boolean openKeyWasDown = false;

    // Updated by a mixin when you hover items in any HandledScreen (inventory/chests/etc.)
    private static volatile ItemStack LAST_HOVERED_STACK = ItemStack.EMPTY;

    public static void updateLastHovered(ItemStack stack) {
        // Copy to avoid accidental mutation
        LAST_HOVERED_STACK = stack == null ? ItemStack.EMPTY : stack.copy();
    }

    public static void clearLastHovered() {
        LAST_HOVERED_STACK = ItemStack.EMPTY;
    }


    // ====== Runtime state ======
    private enum Mode {
        IDLE,
        OPENING_RECIPES_FOR_SEARCH,
        SEARCHING,
        WAITING_PAGE_CHANGE_SEARCH,
        OPENING_RECIPES_FOR_SCANALL,
        SCANNING_ALL,
        WAITING_PAGE_CHANGE_SCANALL
    }

    private static Mode mode = Mode.IDLE;

    // current search target: recipe_id + display name (RU)
    private static String searchRecipeId = "";
    private static String searchDisplayName = "";
    private static int cooldown = 0;
    private static int pagesScanned = 0;
    private static int pagesSearched = 0;
    private static int currentPageInRecipes = 1;
    private static int targetPageForSearch = -1;

    // If we know the target page (learned from scanall), we can choose a direction.
    // IMPORTANT: lock the direction for the whole search to avoid "forward/back" oscillation
    // when the server GUI title/page parsing is unstable or when totalPagesKnown is approximate.
    // null = not decided yet.
    private static Boolean searchGoPrevLocked = null;

    // Search loop detection: remember the first page signature, and stop when we see it again.
    private static String searchStartSignature = "";
    private static String searchWaitingPrevSignature = "";
    private static int searchWaitingTicksLeft = 0;

    // scanall waits for GUI to actually update
    private static String waitingPrevSignature = "";
    private static int waitingTicksLeft = 0;
    private static final int MAX_WAIT_TICKS_FOR_PAGE_CHANGE = 80; // ~4 sec at 20 tps

    // scan results: recipe_id -> row
    private static final Map<String, ItemRow> items = new HashMap<>();
    private static final HashSet<String> seenPageSignatures = new HashSet<>();

    private static class ItemRow {
        final String nameRu;
        final String recipeId;
        final String itemId;
        final String recipeSlot;
        final int page;

        ItemRow(String nameRu, String recipeId, String itemId, String recipeSlot, int page) {
            this.nameRu = nameRu;
            this.recipeId = recipeId;
            this.itemId = itemId;
            this.recipeSlot = recipeSlot;
            this.page = page;
        }
    }

    @Override
    public void onInitializeClient() {
        // Load once on startup (best-effort)
        loadIndex(false);

        OPEN_RECIPE_KEY = KeyBindingHelper.registerKeyBinding(new KeyBinding(
            "key.craftsearch.open_recipe",
            InputUtil.Type.KEYSYM,
            GLFW.GLFW_KEY_R,
            "category.craftsearch"
        ));


        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            dispatcher.register(literal("craft")
                // /craft reload
                .then(literal("reload")
                    .executes(ctx -> {
                        int count = loadIndex(true);
                        if (MC.player != null) {
                            MC.player.sendMessage(Text.literal("[CraftSearch] Перезагрузил items.csv: " + count + " предметов"), false);
                        }
                        return 1;
                    })
                )

                // /craft search <RU name>
                .then(literal("search")
                    .then(argument("item", StringArgumentType.greedyString())
                        .suggests(CraftSearchClient::suggestRuNames)
                        .executes(ctx -> {
                            String ruName = StringArgumentType.getString(ctx, "item").trim();
                            handleRuSearchCommand(ruName);
                            return 1;
                        })
                    )
                )

                // Debug: /craft id <recipe_id>
                .then(literal("id")
                    .then(argument("recipe_id", StringArgumentType.greedyString())
                        .executes(ctx -> {
                            String recipeId = StringArgumentType.getString(ctx, "recipe_id").trim();
                            startSearchByRecipeId(recipeId, recipeId);
                            return 1;
                        })
                    )
                )

                // Debug: /craft scanall
                .then(literal("scanall")
                    .executes(ctx -> {
                        if (MC.player == null) return 1;
                        if (mode != Mode.IDLE) {
                            MC.player.sendMessage(Text.literal("[CraftSearch] Уже выполняется другая задача. Подожди завершения."), false);
                            return 1;
                        }

                        items.clear();
                        seenPageSignatures.clear();
                        pagesScanned = 0;
                        cooldown = 0;
                        waitingPrevSignature = "";
                        waitingTicksLeft = 0;

                        MC.player.sendMessage(Text.literal("[CraftSearch] Обновляю список предметов... Открываю /recipes"), false);
                        MC.player.networkHandler.sendChatCommand("recipes");
                        mode = Mode.OPENING_RECIPES_FOR_SCANALL;
                        return 1;
                    })
                )

            );
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> onTick());
    }

    // ===== Command handlers =====

    private static void handleRuSearchCommand(String ruName) {
        if (MC.player == null) return;

        // Refresh index if it hasn't been loaded in a while (helps if file was updated)
        if (System.currentTimeMillis() - indexLastLoadedAtMs > 15_000L) {
            loadIndex(false);
        }

        if (ruName.isBlank()) {
            MC.player.sendMessage(Text.literal("[CraftSearch] Используй: /craft search <название предмета на русском>"), false);
            return;
        }

        // 1) Exact match (case-insensitive)
        String recipeId = findRecipeIdByRuExact(ruName);
        String displayName = ruName;

        // 2) If not found, try unique partial match
        if (recipeId == null) {
            List<String> matches = findRuNamesContaining(ruName);
            if (matches.size() == 1) {
                displayName = matches.get(0);
                recipeId = findRecipeIdByRuExact(displayName);
            } else if (matches.size() > 1) {
                // Too many matches -> show a short list
                MC.player.sendMessage(Text.literal("[CraftSearch] Найдено несколько вариантов (используй TAB):"), false);
                int shown = 0;
                for (String m : matches) {
                    MC.player.sendMessage(Text.literal("  - " + m), false);
                    shown++;
                    if (shown >= 10) break;
                }
                return;
            }
        }

        // 3) Fallback: assume the user typed recipe_id directly
        if (recipeId == null) {
            recipeId = ruName;
            MC.player.sendMessage(Text.literal("[CraftSearch] В списке нет точного совпадения. Попробую найти по идентификатору: " + recipeId), false);
        }

        startSearchByRecipeId(recipeId, displayName);
    }

    private static void startSearchByRecipeId(String recipeId, String displayName) {
        if (MC.player == null) return;

        if (mode != Mode.IDLE) {
            MC.player.sendMessage(Text.literal("[CraftSearch] Сейчас выполняется другая задача. Подожди."), false);
            return;
        }

        searchRecipeId = recipeId.trim();
        searchDisplayName = (displayName == null || displayName.isBlank()) ? searchRecipeId : displayName.trim();
        pagesSearched = 0;
        searchStartSignature = "";
        searchWaitingPrevSignature = "";
        searchWaitingTicksLeft = 0;
        searchGoPrevLocked = null;
        targetPageForSearch = recipeIdToPage.getOrDefault(searchRecipeId, -1);
        int parsedStartPage = tryParsePageFromCurrentScreenTitle();
        currentPageInRecipes = Math.max(1, parsedStartPage > 0 ? parsedStartPage : 1);
        cooldown = 0;

        // (chat spam removed) search progress messages are intentionally not sent to chat

        // If we are already inside the server /recipes GUI, search there without re-sending the command
        if (MC.currentScreen instanceof HandledScreen<?> hs && looksLikeRecipesGui(hs.getScreenHandler())) {
            mode = Mode.SEARCHING;
            cooldown = ACTION_COOLDOWN_TICKS;
            return;
        }

        MC.player.networkHandler.sendChatCommand("recipes");
        mode = Mode.OPENING_RECIPES_FOR_SEARCH;
    }

    // ===== Tick logic =====

    private static void onTick() {
        if (MC.player == null) return;
        // Keybind action is handled inside GUI via HandledScreen keyPressed mixin.
        // Keeping it out of the global tick prevents double-triggering and respects remapped keys.
        if (cooldown > 0) { cooldown--; return; }

        if (mode == Mode.OPENING_RECIPES_FOR_SEARCH) {
            if (MC.currentScreen instanceof HandledScreen<?>) {
                mode = Mode.SEARCHING;
                cooldown = ACTION_COOLDOWN_TICKS;
            }
            return;
        }

        if (mode == Mode.OPENING_RECIPES_FOR_SCANALL) {
            if (MC.currentScreen instanceof HandledScreen<?>) {
                mode = Mode.SCANNING_ALL;
                cooldown = ACTION_COOLDOWN_TICKS;
            }
            return;
        }

        // Search mode: flip pages until we detect a loop (we reached the first page again)
        if (mode == Mode.SEARCHING) {
            if (!(MC.currentScreen instanceof HandledScreen<?> hs)) {
                MC.player.sendMessage(Text.literal("[CraftSearch] GUI закрыт. Остановлено."), false);
                mode = Mode.IDLE;
                return;
            }

            ScreenHandler handler = hs.getScreenHandler();

            // Ensure we're on the main list: click "Назад" if present
            Integer backSlot = findBackSlot(handler);
            if (backSlot != null) {
                clickSlot(handler, backSlot, 0);
                cooldown = ACTION_COOLDOWN_TICKS;
                return;
            }

            // Ensure category is "все предметы" (cycle category button until it matches)
            if (!isAllItemsCategory(handler)) {
                Integer catSlot = findCategorySlot(handler);
                if (catSlot != null) {
                    clickSlot(handler, catSlot, 0);
                    cooldown = ACTION_COOLDOWN_TICKS;
                    return;
                }
            }

            // Loop detection based on visible page signature
            String signature = pageSignature(handler);
            if (!signature.isEmpty()) {
                if (searchStartSignature.isEmpty()) {
                    searchStartSignature = signature;
                } else if (pagesSearched > 0 && signature.equals(searchStartSignature)) {
                    MC.player.sendMessage(Text.literal("[CraftSearch] Рецепт \"" + searchDisplayName + "\" не найден."), false);
                    mode = Mode.IDLE;
                    return;
                }
            }

            Integer targetSlot = findTargetSlot(handler, searchRecipeId);
            if (targetSlot != null) {
                // Left-click to open
                clickSlot(handler, targetSlot, 0);
                mode = Mode.IDLE;
                return;
            }

            // Update page estimate from title if the server shows it (e.g. "(3/10)")
            int parsedPage = tryParsePageFromCurrentScreenTitle();
            if (parsedPage > 0) currentPageInRecipes = parsedPage;

            // No fixed page limit: we'll stop only when we loop back to the first page.

            // Choose direction.
            // If we know the target page (learned from scanall), we can pick the shortest route,
            // but we MUST lock the choice for the whole search to avoid "next/prev" oscillation.
            boolean goPrev;
            if (searchGoPrevLocked != null) {
                goPrev = searchGoPrevLocked;
            } else {
                goPrev = false;
                if (targetPageForSearch > 0 && totalPagesKnown > 0 && currentPageInRecipes > 0) {
                    int total = totalPagesKnown;
                    int distNext = Math.floorMod(targetPageForSearch - currentPageInRecipes, total);
                    int distPrev = Math.floorMod(currentPageInRecipes - targetPageForSearch, total);
                    goPrev = (distPrev > 0) && (distPrev < distNext);
                }
            }

            Integer navSlot = goPrev ? findPrevPageSlot(handler) : findNextPageSlot(handler);
            if (navSlot == null) {
                // Fallback to the other direction if button is missing
                navSlot = goPrev ? findNextPageSlot(handler) : findPrevPageSlot(handler);
                goPrev = !goPrev;
            }
            if (navSlot == null) {
                MC.player.sendMessage(Text.literal("[CraftSearch] Не вижу кнопки перелистывания страниц. Остановлено."), false);
                mode = Mode.IDLE;
                return;
            }

            clickSlot(handler, navSlot, 0);
            pagesSearched++;
            searchWaitingPrevSignature = signature;
            searchWaitingTicksLeft = MAX_WAIT_TICKS_FOR_PAGE_CHANGE;
            mode = Mode.WAITING_PAGE_CHANGE_SEARCH;

            // Lock the direction we actually used (also covers the fallback case)
            if (searchGoPrevLocked == null) {
                searchGoPrevLocked = goPrev;
            }

            // Maintain our own page counter (helps when title has no page numbers)
            if (goPrev) {
                currentPageInRecipes = (totalPagesKnown > 0)
                    ? ((currentPageInRecipes + totalPagesKnown - 2) % totalPagesKnown) + 1
                    : Math.max(1, currentPageInRecipes - 1);
            } else {
                currentPageInRecipes = (totalPagesKnown > 0)
                    ? ((currentPageInRecipes) % totalPagesKnown) + 1
                    : (currentPageInRecipes + 1);
            }

            // (chat spam removed) do not print per-page search progress
            cooldown = ACTION_COOLDOWN_TICKS;
            return;
        }

        // search wait page change (prevents false loop detection on laggy servers)
        if (mode == Mode.WAITING_PAGE_CHANGE_SEARCH) {
            if (!(MC.currentScreen instanceof HandledScreen<?> hs)) {
                MC.player.sendMessage(Text.literal("[CraftSearch] GUI закрыт. Остановлено."), false);
                mode = Mode.IDLE;
                return;
            }

            ScreenHandler handler = hs.getScreenHandler();
            String nowSig = pageSignature(handler);
            if (!nowSig.isEmpty() && !nowSig.equals(searchWaitingPrevSignature)) {
                mode = Mode.SEARCHING;
                cooldown = 0;
                return;
            }

            searchWaitingTicksLeft--;
            if (searchWaitingTicksLeft <= 0) {
                // Give up waiting; continue searching anyway.
                mode = Mode.SEARCHING;
                cooldown = 0;
                return;
            }

            cooldown = 1;
            return;
        }

        // scanall wait page change
        if (mode == Mode.WAITING_PAGE_CHANGE_SCANALL) {
            if (!(MC.currentScreen instanceof HandledScreen<?> hs)) {
                MC.player.sendMessage(Text.literal("[CraftSearch] Обновление списка остановлено: GUI закрыт."), false);
                mode = Mode.IDLE;
                return;
            }

            ScreenHandler handler = hs.getScreenHandler();

            // Ensure we're on the main list: click "Назад" if present
            Integer backSlot = findBackSlot(handler);
            if (backSlot != null) {
                clickSlot(handler, backSlot, 0);
                cooldown = ACTION_COOLDOWN_TICKS;
                return;
            }

            // Ensure category is "все предметы" (cycle category button until it matches)
            if (!isAllItemsCategory(handler)) {
                Integer catSlot = findCategorySlot(handler);
                if (catSlot != null) {
                    clickSlot(handler, catSlot, 0);
                    cooldown = ACTION_COOLDOWN_TICKS;
                    return;
                }
            }

            String currentSig = pageSignature(handler);

            if (!currentSig.isEmpty() && !currentSig.equals(waitingPrevSignature)) {
                mode = Mode.SCANNING_ALL;
                cooldown = 0;
                return;
            }

            waitingTicksLeft--;
            if (waitingTicksLeft <= 0) {
                mode = Mode.SCANNING_ALL;
                cooldown = 0;
                return;
            }

            cooldown = 1;
            return;
        }

        // scanall
        if (mode == Mode.SCANNING_ALL) {
            if (!(MC.currentScreen instanceof HandledScreen<?> hs)) {
                MC.player.sendMessage(Text.literal("[CraftSearch] Обновление списка остановлено: GUI закрыт."), false);
                mode = Mode.IDLE;
                return;
            }

            if (pagesScanned >= MAX_PAGES_SCANALL) {
                MC.player.sendMessage(Text.literal("[CraftSearch] Обновление списка: достигнут лимит страниц (" + MAX_PAGES_SCANALL + "). Завершаю."), false);
                saveCsv();
                mode = Mode.IDLE;
                return;
            }

            ScreenHandler handler = hs.getScreenHandler();

            // Ensure we're on the main list: click "Назад" if present
            Integer backSlot = findBackSlot(handler);
            if (backSlot != null) {
                clickSlot(handler, backSlot, 0);
                cooldown = ACTION_COOLDOWN_TICKS;
                return;
            }

            // Ensure category is "все предметы" (cycle category button until it matches)
            if (!isAllItemsCategory(handler)) {
                Integer catSlot = findCategorySlot(handler);
                if (catSlot != null) {
                    clickSlot(handler, catSlot, 0);
                    cooldown = ACTION_COOLDOWN_TICKS;
                    return;
                }
            }


            String signature = pageSignature(handler);
            if (!signature.isEmpty() && seenPageSignatures.contains(signature)) {
                MC.player.sendMessage(Text.literal("[CraftSearch] Обновление списка завершено (дошёл до первой страницы снова)."), false);
                saveCsv();
                totalPagesKnown = Math.max(totalPagesKnown, pagesScanned);
                MC.player.sendMessage(Text.literal("[CraftSearch] Сохранено предметов: " + items.size()), false);
                mode = Mode.IDLE;
                return;
            }
            if (!signature.isEmpty()) {
                seenPageSignatures.add(signature);
            }

            int currentPage = pagesScanned + 1;
            int added = collectFromHandler(handler, currentPage);
            pagesScanned++;
            MC.player.sendMessage(Text.literal("[CraftSearch] Страница " + pagesScanned + ": +" + added + " (всего " + items.size() + ")"), false);

            Integer nextSlot = findNextPageSlot(handler);
            if (nextSlot == null) {
                MC.player.sendMessage(Text.literal("[CraftSearch] Обновление списка: не вижу кнопку следующей страницы. Завершаю."), false);
                saveCsv();
                mode = Mode.IDLE;
                return;
            }

            clickSlot(handler, nextSlot, 0);
            waitingPrevSignature = signature;
            waitingTicksLeft = MAX_WAIT_TICKS_FOR_PAGE_CHANGE;
            mode = Mode.WAITING_PAGE_CHANGE_SCANALL;
            cooldown = ACTION_COOLDOWN_TICKS;
        }
    }

    // ===== Suggestions =====

    private static CompletableFuture<Suggestions> suggestRuNames(CommandContext<FabricClientCommandSource> ctx, SuggestionsBuilder builder) {
        // Ensure index is loaded
        if (ruNamesForSuggestions.isEmpty()) {
            loadIndex(false);
        }

        String remainingLower = builder.getRemaining().toLowerCase(Locale.ROOT);

        // Simple prefix matching (fast and good for TAB)
        for (String name : ruNamesForSuggestions) {
            if (remainingLower.isEmpty() || name.toLowerCase(Locale.ROOT).startsWith(remainingLower)) {
                builder.suggest(name);
            }
        }

        return builder.buildFuture();
    }

    // ===== Index loading =====

    /**
     * @return number of items loaded
     */
    private static int loadIndex(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - indexLastLoadedAtMs < 5_000L && !ruNameToRecipeId.isEmpty()) {
            return ruNameToRecipeId.size();
        }

        ruNameToRecipeId.clear();
        ruNamesForSuggestions.clear();
        recipeIdToPage.clear();
        totalPagesKnown = 0;

        if (!Files.exists(ITEMS_CSV_PATH)) {
            indexLastLoadedAtMs = now;
            return 0;
        }

        try {
            List<String> lines = Files.readAllLines(ITEMS_CSV_PATH, StandardCharsets.UTF_8);
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i).trim();
                if (line.isEmpty()) continue;
                if (i == 0 && line.toLowerCase(Locale.ROOT).startsWith("name_ru")) continue; // header

                // CSV is simple: name_ru,recipe_id,item_id,recipe_slot,page (commas in names were sanitized earlier)
                String[] parts = line.split(",", -1);
                if (parts.length < 2) continue;

                String nameRu = parts[0].trim();
                String recipeId = parts[1].trim();
                if (nameRu.isEmpty() || recipeId.isEmpty()) continue;

                // keep first occurrence
                String key = nameRu.toLowerCase(Locale.ROOT);
                if (!ruNameToRecipeId.containsKey(key)) {
                    ruNameToRecipeId.put(key, recipeId);
                    ruNamesForSuggestions.add(nameRu);
                }

                // page (optional)
                if (parts.length >= 5) {
                    try {
                        int page = Integer.parseInt(parts[4].trim());
                        if (page > 0) {
                            recipeIdToPage.putIfAbsent(recipeId, page);
                            totalPagesKnown = Math.max(totalPagesKnown, page);
                        }
                    } catch (NumberFormatException ignored) {
                        // ignore
                    }
                }
            }

            // stable order for TAB
            ruNamesForSuggestions.sort(String.CASE_INSENSITIVE_ORDER);
        } catch (IOException ignored) {
            // ignore
        }

        indexLastLoadedAtMs = now;
        return ruNameToRecipeId.size();
    }

    private static String findRecipeIdByRuExact(String ruName) {
        if (ruName == null) return null;
        return ruNameToRecipeId.get(ruName.trim().toLowerCase(Locale.ROOT));
    }

    private static List<String> findRuNamesContaining(String fragment) {
        String f = fragment.toLowerCase(Locale.ROOT);
        ArrayList<String> out = new ArrayList<>();
        for (String name : ruNamesForSuggestions) {
            if (name.toLowerCase(Locale.ROOT).contains(f)) {
                out.add(name);
            }
        }
        return out;
    }

    // ===== Scan helpers =====

    private static int collectFromHandler(ScreenHandler handler, int page) {
        int added = 0;
        for (Slot slot : handler.slots) {
            ItemStack stack = slot.getStack();
            if (stack == null || stack.isEmpty()) continue;

            String recipeId = extractPublicBukkitValue(stack, RECIPE_ID_KEY);
            if (recipeId == null || recipeId.isBlank()) continue;
            if (items.containsKey(recipeId)) continue;

            String nameRu = stack.getName().getString();
            String itemId = String.valueOf(stack.getItem());
            String recipeSlot = extractPublicBukkitValue(stack, RECIPE_SLOT_KEY);

            items.put(recipeId, new ItemRow(nameRu, recipeId, itemId, recipeSlot == null ? "" : recipeSlot, page));
            added++;
        }
        return added;
    }

    private static String pageSignature(ScreenHandler handler) {
        List<String> ids = new ArrayList<>();
        for (Slot slot : handler.slots) {
            ItemStack stack = slot.getStack();
            if (stack == null || stack.isEmpty()) continue;
            String recipeId = extractPublicBukkitValue(stack, RECIPE_ID_KEY);
            if (recipeId != null && !recipeId.isBlank()) ids.add(recipeId);
        }
        if (ids.isEmpty()) return "";
        Collections.sort(ids);
        return String.join("|", ids);
    }

    private static void saveCsv() {
        try {
            Path cfg = FabricLoader.getInstance().getConfigDir();
            Path dir = cfg.resolve("craftsearch");
            Files.createDirectories(dir);

            Path file = dir.resolve("items.csv");

            StringBuilder sb = new StringBuilder();
            sb.append("name_ru,recipe_id,item_id,recipe_slot,page\n");
            for (ItemRow r : items.values()) {
                sb.append(csvSafe(r.nameRu)).append(",")
                    .append(csvSafe(r.recipeId)).append(",")
                    .append(csvSafe(r.itemId)).append(",")
                    .append(csvSafe(r.recipeSlot)).append(",")
                    .append(r.page).append("\n");
            }

            Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            if (MC.player != null) {
                MC.player.sendMessage(Text.literal("[CraftSearch] Не смог сохранить CSV: " + e.getMessage()), false);
            }
        }
    }

    private static String csvSafe(String s) {
        if (s == null) return "";
        return s.replace("\n", " ").replace("\r", " ").replace(",", " ");
    }



    // ===== Keybind =====

	/**
	 * Called from our HandledScreen mixin.
	 * We handle the key press at the GUI level because some server GUIs
	 * may consume key events in a way that makes KeyBinding#wasPressed() unreliable.
	 */
	public static boolean handleOpenRecipeKeyPressed(int keyCode, int scanCode) {
		if (MC == null || MC.player == null || OPEN_RECIPE_KEY == null) return false;
		// Only react inside GUI screens (prevents chat spam).
		if (!(MC.currentScreen instanceof HandledScreen<?>)) return false;
		// Respect the user's keybind setting (and don't hardcode any key).
		// IMPORTANT: do NOT use reflection here. The production jar is remapped to Intermediary,
		// so reflection on Yarn names can silently fail and make the keybind look "broken".
		if (!OPEN_RECIPE_KEY.matchesKey(keyCode, scanCode)) return false;
		onOpenRecipeKeyPressed();
		return true;
	}

    private static void handleKeybindTick() {
        if (MC.player == null || OPEN_RECIPE_KEY == null) return;

        // Respect user's keybind setting (no hardcoded R).
        // We also do NOT spam chat when player is not in a GUI.
        while (OPEN_RECIPE_KEY.wasPressed()) {
            if (!(MC.currentScreen instanceof HandledScreen<?>)) {
                // silently ignore outside any GUI
                return;
            }
            onOpenRecipeKeyPressed();
        }
    }

    private static void onOpenRecipeKeyPressed() {
        if (MC.player == null) return;
        if (mode != Mode.IDLE) {
            MC.player.sendMessage(Text.literal("[CraftSearch] Сейчас выполняется другая задача. Подожди."), false);
            return;
        }

        // Keybind should only work inside GUI. If no GUI is open, do nothing (no chat spam).
        if (!(MC.currentScreen instanceof HandledScreen<?>)) {
            return;
        }

        ItemStack stack = LAST_HOVERED_STACK;
        if (stack == null || stack.isEmpty()) {
            MC.player.sendMessage(Text.literal("[CraftSearch] Наведи курсор на предмет в слоте."), false);
            return;
        }
		// We only support searching custom server recipes.
		// Determine display name (RU) and check it exists in our index.
		String ruName = stack.getName().getString();
		if (ruName == null || ruName.isBlank()) {
			MC.player.sendMessage(Text.literal("[CraftSearch] Не могу определить название предмета."), false);
			return;
		}
		String mappedRecipeId = ruNameToRecipeId.get(ruName.trim().toLowerCase(Locale.ROOT));
		if (mappedRecipeId == null || mappedRecipeId.isBlank()) {
			MC.player.sendMessage(Text.literal("[CraftSearch] Этого предмета нет в списке кастомных крафтов."), false);
			return;
		}
		startSearchByRecipeId(mappedRecipeId, ruName);
    }

    /**
     * Returns the slot under the mouse cursor in the currently open HandledScreen.
     *
     * Why so defensive?
     * - Some screens don't update focusedSlot reliably.
     * - We avoid mixins by using reflection to call HandledScreen#getSlotAt(double,double) when present.
     */
    private static Slot getSlotUnderMouseSafe(HandledScreen<?> hs) {
        // 1) Best effort: call protected getSlotAt(mouseX, mouseY) via reflection.
        try {
            double mx = getScaledMouseX();
            double my = getScaledMouseY();
            var m = HandledScreen.class.getDeclaredMethod("getSlotAt", double.class, double.class);
            m.setAccessible(true);
            Object v = m.invoke(hs, mx, my);
            if (v instanceof Slot s) return s;
        } catch (Throwable ignored) {
        }

        // 1.5) Some mappings rename getSlotAt; try a coordinate hit-test over handler slots.
        try {
            double mx = getScaledMouseX();
            double my = getScaledMouseY();
            int left = getIntFieldAny(hs, "x", "leftPos", "left", "guiLeft");
            int top = getIntFieldAny(hs, "y", "topPos", "top", "guiTop");
            ScreenHandler handler = hs.getScreenHandler();
            for (Slot s : handler.slots) {
                // Slot coordinates are relative to the GUI origin
                int sx = left + s.x;
                int sy = top + s.y;
                if (mx >= sx && mx < sx + 16 && my >= sy && my < sy + 16) {
                    return s;
                }
            }
        } catch (Throwable ignored) {
        }

        // 2) Fallback: read focusedSlot (works in many vanilla-style screens).
        try {
            var f = HandledScreen.class.getDeclaredField("focusedSlot");
            f.setAccessible(true);
            Object v = f.get(hs);
            if (v instanceof Slot s) return s;
        } catch (Throwable ignored) {
        }

        return null;
    }

    private static int getIntFieldAny(Object obj, String... names) {
        // Walk the class hierarchy because GUI position fields are usually declared in HandledScreen,
        // not in the concrete screen class (e.g., InventoryScreen).
        for (String n : names) {
            Class<?> c = obj.getClass();
            while (c != null) {
                try {
                    var f = c.getDeclaredField(n);
                    f.setAccessible(true);
                    Object v = f.get(obj);
                    if (v instanceof Integer i) return i;
                } catch (Throwable ignored) {
                }
                c = c.getSuperclass();
            }

            // As a last resort, try public fields (rare for these, but safe).
            try {
                var f = obj.getClass().getField(n);
                f.setAccessible(true);
                Object v = f.get(obj);
                if (v instanceof Integer i) return i;
            } catch (Throwable ignored) {
            }
        }
        return 0;
    }

    private static double getScaledMouseX() {
        double x = MC.mouse.getX();
        return x * (double) MC.getWindow().getScaledWidth() / (double) MC.getWindow().getWidth();
    }

    private static double getScaledMouseY() {
        double y = MC.mouse.getY();
        return y * (double) MC.getWindow().getScaledHeight() / (double) MC.getWindow().getHeight();
    }

    // ===== Search helpers =====

    private static Integer findTargetSlot(ScreenHandler handler, String recipeIdQuery) {
        String q = recipeIdQuery.toLowerCase(Locale.ROOT);

        for (Slot slot : handler.slots) {
            ItemStack stack = slot.getStack();
            if (stack == null || stack.isEmpty()) continue;

            String recipeId = extractPublicBukkitValue(stack, RECIPE_ID_KEY);
            if (recipeId != null && recipeId.equalsIgnoreCase(q)) return slot.id;
        }

        return null;
    }

    private static Integer findNextPageSlot(ScreenHandler handler) {
        for (Slot slot : handler.slots) {
            ItemStack stack = slot.getStack();
            if (stack == null || stack.isEmpty()) continue;
            if (!stack.isOf(Items.STRUCTURE_VOID)) continue;

            Text customName = stack.get(DataComponentTypes.CUSTOM_NAME);
            if (customName == null) continue;

            if (customName.getString().contains(NEXT_PAGE_TEXT)) return slot.id;
        }
        return null;
    }

    private static Integer findPrevPageSlot(ScreenHandler handler) {
        if (handler == null) return null;
        for (int i = 0; i < handler.slots.size(); i++) {
            ItemStack st = handler.getSlot(i).getStack();
            if (st.isEmpty()) continue;
            String name = getCustomNameString(st);
            if (name != null && name.contains(PREV_PAGE_TEXT)) {
                return i;
            }
        }
        return null;
    }

    private static String getCustomNameString(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return null;
        try {
            Text t = stack.get(DataComponentTypes.CUSTOM_NAME);
            if (t != null) return t.getString();
        } catch (Throwable ignored) {
        }
        try {
            return stack.getName().getString();
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Tries to detect current page from GUI title (patterns like "1/10" or "(1/10)").
     * Returns -1 if unknown.
     */
    private static int tryParsePageFromCurrentScreenTitle() {
        if (!(MC.currentScreen instanceof HandledScreen<?> hs)) return -1;
        try {
            String t = hs.getTitle().getString();
            // Common patterns: "1/10", "(1/10)", "Страница 1/10"
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)\\s*/\\s*(\\d+)").matcher(t);
            if (m.find()) {
                int p = Integer.parseInt(m.group(1));
                int total = Integer.parseInt(m.group(2));
                if (total > 0) {
                    totalPagesKnown = Math.max(totalPagesKnown, total);
                }
                if (p > 0) return p;
            }
        } catch (Exception ignored) {
        }
        return -1;
    }

    // ===== RU index (TAB suggestions + RU name -> recipe_id) =====


    private static boolean looksLikeRecipesGui(ScreenHandler handler) {
        // Heuristic: presence of the Next Page button or Category button made of structure_void
        return findNextPageSlot(handler) != null || findCategorySlot(handler) != null;
    }

    private static Integer findBackSlot(ScreenHandler handler) {
        for (Slot slot : handler.slots) {
            ItemStack stack = slot.getStack();
            if (stack == null || stack.isEmpty()) continue;
            if (!stack.isOf(Items.STRUCTURE_VOID)) continue;
            Text cn = stack.get(DataComponentTypes.CUSTOM_NAME);
            if (cn == null) continue;
            String t = cn.getString();
            if (t != null && t.contains("Назад")) return slot.id;
        }
        return null;
    }

    private static Integer findCategorySlot(ScreenHandler handler) {
        for (Slot slot : handler.slots) {
            ItemStack stack = slot.getStack();
            if (stack == null || stack.isEmpty()) continue;
            if (!stack.isOf(Items.STRUCTURE_VOID)) continue;
            Text cn = stack.get(DataComponentTypes.CUSTOM_NAME);
            if (cn == null) continue;
            String t = cn.getString();
            if (t != null && t.startsWith("Категория:")) return slot.id;
        }
        return null;
    }

    private static boolean isAllItemsCategory(ScreenHandler handler) {
        Integer cat = findCategorySlot(handler);
        if (cat == null) return false;
        ItemStack stack = handler.getSlot(cat).getStack();
        Text cn = stack.get(DataComponentTypes.CUSTOM_NAME);
        if (cn == null) return false;
        String t = cn.getString();
        return t != null && t.contains("все предметы");
    }
    private static String extractPublicBukkitValue(ItemStack stack, String key) {
        NbtComponent customData = stack.get(DataComponentTypes.CUSTOM_DATA);
        if (customData == null) return null;

        NbtCompound root = customData.copyNbt();
        if (root == null) return null;

        NbtCompound pbv = root.getCompound("PublicBukkitValues");
        if (pbv == null || pbv.isEmpty()) return null;
        if (!pbv.contains(key)) return null;

        if (pbv.get(key) instanceof NbtString ns) return ns.asString();
        return pbv.get(key).asString();
    }

    private static void clickSlot(ScreenHandler handler, int slotId, int button) {
        if (MC.interactionManager == null || MC.player == null) return;
        MC.interactionManager.clickSlot(handler.syncId, slotId, button, SlotActionType.PICKUP, MC.player);
    }
}
