package com.phuketlow.bot.sections

import com.google.gson.JsonArray
import com.phuketlow.bot.data.VillaStore
import com.phuketlow.bot.model.Villa
import com.phuketlow.bot.model.VillaFilter
import com.phuketlow.bot.state.ChatStates
import com.phuketlow.bot.telegram.Keyboard
import com.phuketlow.bot.telegram.TelegramClient
import org.slf4j.LoggerFactory

/**
 * Секция «Недвижимость»: аренда и покупка.
 * Данные — из real_estate.xlsx (лист rental).
 * Фото — по публичным URL (GitHub), Telegram скачивает сам.
 *
 * Аренда: экран фильтров (спальни / пляж / цена) → список страницами по 10.
 * Состояние диалога — в [ChatStates] (callback_data ограничен 64 байтами).
 */
object RealEstate {

    private val logger = LoggerFactory.getLogger("RealEstate")

    private const val PAGE_SIZE = 10

    /** Лимит подписи к альбому (sendMediaGroup) — 1024 символа, не 4096. */
    private const val CAPTION_LIMIT = 1024

    /** Варианты цены (нижняя, верхняя) THB/мес для экрана фильтров. */
    private val PRICE_OPTIONS = listOf(
        0 to 30_000,        // до 30к
        30_000 to 50_000,   // от 30к до 50к
        50_000 to 100_000,  // от 50к до 100к
        100_000 to 0        // 100к+
    )

    /** Варианты спален: 1, 2, 3, 4+ (4 = «4 и более»). */
    private val BED_OPTIONS = listOf(1, 2, 3, 4)

    // ─── Обработка callback'ей секции ────────────────────────────────────────

    fun handleCallback(data: String, chatId: Long): SectionResponse {
        return when (data) {
            "real_estate" -> SectionResponse(
                """
🏠 *Недвижимость на Пхукете*

Выберите, что вы хотите сделать:
                """.trimIndent(),
                Keyboard.inline(
                    listOf(
                        "🔑 Арендовать" to "real_estate_rent",
                        "💰 Купить"     to "real_estate_buy"
                    )
                )
            )

            "real_estate_rent" -> {
                if (VillaStore.all().isEmpty()) {
                    SectionResponse(
                        """
🔑 *Аренда недвижимости*

Список пока пуст. Заполните `src/main/xlsx/real_estate.xlsx` (лист `rental`).
                        """.trimIndent(),
                        Keyboard.inline()
                    )
                } else {
                    // Вход в аренду — сразу экран фильтров
                    showFilters(chatId)
                }
            }

            "real_estate_buy" -> {
                if (VillaStore.saleAll().isEmpty()) {
                    SectionResponse(
                        """
💰 *Покупка недвижимости*

Список пока пуст. Заполните `src/main/xlsx/real_estate.xlsx` (лист `buy`).
                        """.trimIndent(),
                        Keyboard.inline()
                    )
                } else {
                    showSaleList(chatId, 0)
                }
            }

            else -> SectionResponse("❓ Неизвестная команда", Keyboard.inline())
        }
    }

    // ─── Экран фильтров ──────────────────────────────────────────────────────

    fun showFilters(chatId: Long): SectionResponse {
        val state = ChatStates.get(chatId)
        val f = state.filter
        val beaches = VillaStore.uniqueBeaches()
        val count = VillaStore.filter(f).size

        val text = buildString {
            appendLine("🔑 *Аренда: фильтры*")
            appendLine()
            appendLine("🛏️ *Спален:* ${bedLabel(f.bedrooms)}")
            appendLine("🏖️ *Пляж:* ${f.beach ?: "любой"}")
            appendLine("💰 *Цена:* ${priceLabel(f.priceFrom, f.priceTo)}${if (f.priceFrom == 0 && f.priceTo == 0) "" else " THB/мес"}")
            appendLine()
            append("Найдено: *$count* объект(ов)")
        }

        val rows = mutableListOf<List<Pair<String, String>>>()

        // Спальни: Любое | 1 | 2 | 3 | 4+
        val bedRow = mutableListOf("Любое" to "f_bed_0")
        bedRow.addAll(BED_OPTIONS.map { n -> (if (n == 4) "4+" else n.toString()) to "f_bed_$n" })
        rows += bedRow

        // Пляж: Любой | <уникальные пляжи> — разбиваем на 2 строки по 5 кнопок,
        // чтобы длинные названия (Банг Тао, Най Харн…) не обрезались.
        val beachButtons = mutableListOf("Любой" to "f_beach_-1")
        beaches.forEachIndexed { i, b -> beachButtons += b to "f_beach_$i" }
        val half = (beachButtons.size + 1) / 2
        rows += beachButtons.subList(0, half)
        if (beachButtons.size > half) rows += beachButtons.subList(half, beachButtons.size)

        // Цена: Любая | до 30к | 30–50к | 50–100к | 100к+
        val priceRow = mutableListOf("Любая" to "f_price_-1")
        PRICE_OPTIONS.forEachIndexed { i, (lo, hi) ->
            priceRow.add(priceRangeLabel(lo, hi) to "f_price_$i")
        }
        rows += priceRow

        // Действия
        rows += listOf("✅ Показать ($count)" to "rent_list")
        rows += listOf("↩️ Сбросить" to "rent_reset")

        return SectionResponse(text, Keyboard.rows(rows))
    }

    /** Применяет один критерий фильтра и перерисовывает экран фильтров. */
    fun applyFilterOption(chatId: Long, data: String): SectionResponse {
        val state = ChatStates.get(chatId)
        val f = state.filter
        val beaches = VillaStore.uniqueBeaches()

        val newFilter = when {
            data.startsWith("f_bed_") -> {
                val n = data.removePrefix("f_bed_").toIntOrNull() ?: 0
                f.copy(bedrooms = n)
            }
            data.startsWith("f_beach_") -> {
                val idx = data.removePrefix("f_beach_").toIntOrNull() ?: -1
                f.copy(beach = beaches.getOrNull(idx))
            }
            data.startsWith("f_price_") -> {
                val idx = data.removePrefix("f_price_").toIntOrNull() ?: -1
                val (lo, hi) = PRICE_OPTIONS.getOrNull(idx) ?: (0 to 0)
                f.copy(priceFrom = lo, priceTo = hi)
            }
            else -> f
        }

        ChatStates.update(chatId) { it.copy(filter = newFilter, page = 0) }
        return showFilters(chatId)
    }

    // ─── Список (пагинация) ──────────────────────────────────────────────────

    fun showList(chatId: Long, page: Int = 0): SectionResponse {
        val state = ChatStates.get(chatId)
        val filtered = VillaStore.filter(state.filter)

        if (filtered.isEmpty()) {
            return SectionResponse(
                """
🔑 *Аренда: ничего не найдено*

Попробуйте изменить или сбросить фильтры.
                """.trimIndent(),
                Keyboard.rows(
                    listOf(
                        listOf("🔍 Фильтры" to "rent_filters"),
                        listOf("↩️ Сбросить" to "rent_reset")
                    )
                )
            )
        }

        val pages = (filtered.size + PAGE_SIZE - 1) / PAGE_SIZE
        val p = page.coerceIn(0, pages - 1)
        val slice = filtered.subList(p * PAGE_SIZE, minOf((p + 1) * PAGE_SIZE, filtered.size))

        val text = buildString {
            appendLine("🔑 *Аренда: ${filtered.size} объект(ов)*")
            appendLine()
            if (!state.filter.isEmpty) {
                appendLine("Фильтры: ${filterSummary(state.filter)}")
                appendLine()
            }
            append("Стр. ${p + 1} из $pages")
        }

        val rows = slice.map { v ->
            listOf(villaButton(v) to "villa_${v.id}")
        }.toMutableList()

        // Навигация
        val nav = mutableListOf<Pair<String, String>>()
        if (p > 0) nav += "⬅️ Назад" to "rent_page_${p - 1}"
        if (p < pages - 1) nav += "Вперёд ➡️" to "rent_page_${p + 1}"
        if (nav.isNotEmpty()) rows += nav

        rows += listOf("🔍 Фильтры" to "rent_filters")

        return SectionResponse(text, Keyboard.rows(rows))
    }

    fun resetFilters(chatId: Long): SectionResponse {
        ChatStates.clear(chatId)
        return showFilters(chatId)
    }

    // ─── Продажа (pre-sale проекты) ─────────────────────────────────────────

    /** Список проектов в продаже (пагинация по 10, без фильтров). */
    fun showSaleList(chatId: Long, page: Int = 0): SectionResponse {
        val all = VillaStore.saleAll()
        if (all.isEmpty()) {
            return SectionResponse(
                """
💰 *Покупка: ничего нет*

Список пока пуст.
                """.trimIndent(),
                Keyboard.rows(listOf(listOf("⬅️ Меню" to "menu")))
            )
        }

        val pages = (all.size + PAGE_SIZE - 1) / PAGE_SIZE
        val p = page.coerceIn(0, pages - 1)
        val slice = all.subList(p * PAGE_SIZE, minOf((p + 1) * PAGE_SIZE, all.size))

        val text = buildString {
            appendLine("💰 *Покупка: ${all.size} проект(ов)*")
            appendLine()
            append("Стр. ${p + 1} из $pages")
        }

        val rows = slice.map { v ->
            listOf(saleButton(v) to "buy_${v.id}")
        }.toMutableList()

        // Навигация
        val nav = mutableListOf<Pair<String, String>>()
        if (p > 0) nav += "⬅️ Назад" to "buy_page_${p - 1}"
        if (p < pages - 1) nav += "Вперёд ➡️" to "buy_page_${p + 1}"
        if (nav.isNotEmpty()) rows += nav

        return SectionResponse(text, Keyboard.rows(rows))
    }

    /** Карточка проекта в продаже: альбом фото + описание (или только текст, если фото нет). */
    fun showSaleCard(chatId: Long, projectId: String) {
        val v = VillaStore.saleById(projectId)
        if (v == null) {
            TelegramClient.sendMessageWithMarkup(
                chatId, "❌ Проект не найден (id=$projectId)", Keyboard.inline()
            )
            return
        }

        val urls = v.photos.map { name -> VillaStore.photoUrl(name) }
        logger.info("Sale ${v.name}: ${v.photos.size} photos in xlsx, ${urls.size} URL(s) ready")

        // Подпись (Markdown). Лимит подписи к альбому — 1024 символа,
        // поэтому описание обрезаем, а характеристики всегда сохраняем.
        val header = buildString {
            appendLine("💰 *${v.name}*")
            appendLine()
        }
        val specs = buildString {
            appendLine()
            appendLine("🏷️ Тип: ${v.category}")
            appendLine("📍 Локация: ${v.beaches.joinToString(", ")}")
            if (v.priceFrom > 0) {
                appendLine("💰 От ${v.priceFrom} THB")
            } else {
                appendLine("💰 Цены уточняйте у менеджера")
            }
            appendLine()
            append("📞 Для бронирования свяжитесь с менеджером")
        }

        val descBudget = CAPTION_LIMIT - header.length - specs.length - 1
        val description = when {
            descBudget <= 40 -> ""                                  // места нет — без описания
            v.description.length > descBudget ->
                v.description.take(descBudget - 1).trimEnd() + "…"  // обрезаем с многоточием
            else -> v.description
        }

        val caption = header +
            (if (description.isNotBlank()) description + "\n" else "") +
            specs

        if (urls.isNotEmpty()) {
            TelegramClient.sendChatAction(chatId, "upload_photo")
            sendPhotoAlbum(chatId, urls, caption)
        } else {
            // Без фото — текст с кнопками.
            val rows = mutableListOf<List<Pair<String, String>>>()
            rows += listOf("⬅️ К списку" to "buy_list")
            rows += listOf("📞 Менеджер" to "support")
            TelegramClient.sendMessageWithMarkup(chatId, caption, Keyboard.rows(rows))
        }
    }

    // ─── Помощники ───────────────────────────────────────────────────────────

    private fun villaButton(v: Villa): String {
        val price = if (v.priceFrom > 0) " · от ${v.priceFrom} THB/мес" else ""
        return "• ${v.name} · ${v.bedrooms} сп.$price"
    }

    private fun saleButton(v: Villa): String {
        val price = if (v.priceFrom > 0) " · от ${v.priceFrom} THB" else ""
        return "• ${v.name} · ${v.category}$price"
    }

    private fun bedLabel(n: Int): String = when (n) {
        0 -> "любое"
        4 -> "4+"
        else -> n.toString()
    }

    private fun priceLabel(lo: Int, hi: Int): String =
        if (lo == 0 && hi == 0) "любая" else priceRangeLabel(lo, hi)

    private fun priceRangeLabel(lo: Int, hi: Int): String = when {
        lo == 0 && hi > 0 -> "до ${hi / 1000}к"
        hi == 0 -> "${lo / 1000}к+"
        else -> "${lo / 1000}–${hi / 1000}к"
    }

    private fun filterSummary(f: VillaFilter): String = buildList {
        if (f.bedrooms > 0) add("спален ${bedLabel(f.bedrooms)}")
        if (f.beach != null) add("пляж ${f.beach}")
        if (f.priceFrom > 0 || f.priceTo > 0) add("${priceLabel(f.priceFrom, f.priceTo)} THB")
    }.joinToString(", ")

    // ─── Карточка виллы (альбом фото + описание) ────────────────────────────

    fun showVillaCard(chatId: Long, villaId: String) {
        val v = VillaStore.findById(villaId)
        if (v == null) {
            TelegramClient.sendMessageWithMarkup(
                chatId, "❌ Вилла не найдена (id=$villaId)", Keyboard.inline()
            )
            return
        }

        // Фото — по публичным ссылкам (GitHub). Telegram скачивает их сам.
        val urls = v.photos.map { name -> VillaStore.photoUrl(name) }
        logger.info("Villa ${v.name}: ${v.photos.size} photos in xlsx, ${urls.size} URL(s) ready")

        // Подпись для альбома (Markdown).
        // Лимит подписи к альбому — 1024 символа, поэтому описание обрезаем,
        // а характеристики (категория/спальни/пляж/цена) всегда сохраняем.
        val header = buildString {
            appendLine("🏝️ *${v.name}*")
            appendLine()
        }
        val specs = buildString {
            appendLine()
            appendLine("🏷️ Категория: ${v.category}")
            appendLine("🛏️ Спален: ${v.bedrooms}")
            appendLine("🏖️ Пляж: ${v.beaches.joinToString(", ")}")
            if (v.priceFrom > 0) {
                appendLine("💰 От ${v.priceFrom} THB за месяц")
                appendLine("_Точная стоимость зависит от месяца — уточнит менеджер_")
            }
            appendLine()
            append("📷 Фото: ${urls.size}")
        }

        val descBudget = CAPTION_LIMIT - header.length - specs.length - 1
        val description = when {
            descBudget <= 40 -> ""                                  // места нет — без описания
            v.description.length > descBudget ->
                v.description.take(descBudget - 1).trimEnd() + "…"  // обрезаем с многоточием
            else -> v.description
        }

        val caption = header +
            (if (description.isNotBlank()) description + "\n" else "") +
            specs

        if (urls.isNotEmpty()) {
            TelegramClient.sendChatAction(chatId, "upload_photo")
            sendPhotoAlbum(chatId, urls, caption)
        } else {
            TelegramClient.sendMessage(chatId, caption)
        }
    }

    // ─── Отправка альбома по URL ─────────────────────────────────────────────

    private fun sendPhotoAlbum(chatId: Long, urls: List<String>, caption: String) {
        val photos = urls.take(10)
        logger.info("sendMediaGroup (URL): sending ${photos.size} photo(s) to chat $chatId")

        val array = JsonArray()
        photos.forEachIndexed { i, url ->
            val obj = com.google.gson.JsonObject()
            obj.addProperty("type", "photo")
            obj.addProperty("media", url)
            if (i == 0 && caption.isNotEmpty()) obj.addProperty("caption", caption)
            array.add(obj)
        }

        // Retry: Telegram периодически не успевает скачать фото по URL
        // (WEBPAGE_CURL_FAILED) — тогда падает вся группа. Повторяем с паузой.
        val maxAttempts = 3
        for (attempt in 1..maxAttempts) {
            if (TelegramClient.sendMediaGroup(chatId, array)) {
                return
            }
            if (attempt < maxAttempts) {
                val delayMs = 1500L * attempt
                logger.info("sendMediaGroup retry $attempt/$maxAttempts in ${delayMs}ms")
                Thread.sleep(delayMs)
            }
        }
        logger.warn("sendMediaGroup failed after $maxAttempts attempts — sending caption only")
        TelegramClient.sendMessage(chatId, caption)
    }
}
