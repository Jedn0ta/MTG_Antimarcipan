package com.example.antimarcipan.data

import com.example.antimarcipan.i18n.tr

import android.content.Context
import com.example.antimarcipan.data.local.CollectionCard
import com.example.antimarcipan.data.local.CollectionDao
import com.example.antimarcipan.data.scryfall.ScryfallApi
import com.example.antimarcipan.data.scryfall.ScryfallCard
import com.example.antimarcipan.scan.OcrParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.Locale


/** Resolves scanned text into cards and manages the local collection. */
class CollectionRepository(
    private val dao: CollectionDao,
    private val appContext: Context,
    private val scryfall: ScryfallApi = Network.scryfall,
) {
    val cards: Flow<List<CollectionCard>> = dao.observeAll()
    val count: Flow<Int> = dao.observeCount()

    // Vlastní klient na stahování obrázků (bez Scryfall rate-limiteru).
    private val imageClient = OkHttpClient.Builder()
        .callTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    /**
     * Identifikuje kartu z OCR textu. Nejdřív najde kartu podle jména (fuzzy),
     * a pokud se z fotky podařilo přečíst edici (set kód + číslo) a sedí na
     * stejnou kartu, vrátí rovnou ten konkrétní tisk — tedy správnou edici.
     */
    /** Obnoví ceny všech uložených karet (nejvýš jednou za 12 h, pokud není [force]). */
    /** Kdy se naposledy aktualizovaly ceny (ms, 0 = nikdy). */
    fun lastPriceUpdate(): Long = appContext.getSharedPreferences("prices", Context.MODE_PRIVATE).getLong("last", 0L)

    suspend fun refreshPrices(force: Boolean = false, progress: (Float) -> Unit = {}): Result<Int> = runCatching {
        val prefs = appContext.getSharedPreferences("prices", Context.MODE_PRIVATE)
        val last = prefs.getLong("last", 0L)
        if (!force && System.currentTimeMillis() - last < 12 * 3600_000L) return@runCatching 0
        val ids = dao.allIds()
        var n = 0
        val chunks = ids.chunked(75)
        chunks.forEachIndexed { ci, chunk ->
            progress(ci.toFloat() / chunks.size.coerceAtLeast(1))
            val res = scryfall.collectionById(
                com.example.antimarcipan.data.scryfall.IdCollectionRequest(
                    chunk.map { com.example.antimarcipan.data.scryfall.IdIdentifier(it) }
                )
            )
            res.data.forEach { c -> dao.updatePrices(c.id, c.prices?.usd, c.prices?.eur); n++ }
            kotlinx.coroutines.delay(120)
        }
        prefs.edit().putLong("last", System.currentTimeMillis()).apply()
        n
    }

    /** Najde kartu podle levého spodního rohu (číslo + kód edice) — i pro cizojazyčné karty. */
    suspend fun lookupByCorner(rawText: String, strict: Boolean = false): Result<ScryfallCard> = runCatching {
        val (numbers, sets) = OcrParser.parseCorner(rawText, strict)
        require(numbers.isNotEmpty() && sets.isNotEmpty()) { tr("V rohu není čitelné číslo a edice") }
        // Málo pokusů — Scryfall jinak dočasně blokuje dotazy (429) a pak se nenajde nic.
        val maxTries = if (strict) 1 else 4
        var tries = 0
        for (set in sets) for (n in numbers) {
            if (tries++ >= maxTries) break
            runCatching { scryfall.cardBySetAndNumber(set.lowercase(Locale.ROOT), n) }
                .getOrNull()?.let { return@runCatching it }
        }
        error(tr("Kombinace edice a čísla nenalezena"))
    }

    /** Jen podle jména (fuzzy), bez náhradního hledání podle rohu — pro multisken. */
    suspend fun lookupNameOnly(name: String): Result<ScryfallCard> = runCatching {
        require(name.trim().length >= 3)
        scryfall.cardByFuzzyName(name.trim())
    }

    /** Poslední karta nalezená podle cizojazyčného jména: „Blitzschlag (němčina)“. */
    @Volatile var lastForeign: String? = null

    private val LANG_CS = mapOf(
        "de" to tr("němčina"), "fr" to tr("francouzština"), "it" to tr("italština"), "es" to tr("španělština"),
        "pt" to tr("portugalština"), "ru" to tr("ruština"), "ja" to tr("japonština"), "ko" to tr("korejština"),
        "zhs" to tr("čínština"), "zht" to tr("čínština"), "ph" to tr("phyrexianština"),
    )

    /**
     * Cizojazyčné jméno (Blitzschlag, Éclair…) → anglická karta. Scryfall hledá i v tištěných
     * jménech jiných jazyků; vrátíme anglický tisk ze stejné edice (anglický text).
     */
    suspend fun lookupForeignName(name: String): Result<ScryfallCard> = runCatching {
        require(name.trim().length >= 3)
        val hit = scryfall.search(
            query = "\"${name.trim()}\" -lang:en",
            order = "released", unique = "prints", multilingual = true,
        ).data.first()
        val english = runCatching { scryfall.cardBySetAndNumber(hit.set!!, hit.collectorNumber!!) }
            .getOrNull()?.takeIf { it.lang == null || it.lang == "en" }
            ?: scryfall.cardByExactName(hit.name)
        lastForeign = "${hit.printedName ?: name} (${LANG_CS[hit.lang] ?: hit.lang ?: "cizí jazyk"})"
        english
    }

    suspend fun lookup(rawText: String): Result<ScryfallCard> = runCatching {
        lastForeign = null
        val parsed = OcrParser.parse(rawText)
        require(parsed.nameGuess.length >= 3) { tr("Text příliš krátký na jméno karty") }

        val fuzzy = runCatching { scryfall.cardByFuzzyName(parsed.nameGuess) }
        // Fuzzy občas „najde“ podobně znějící anglickou kartu i pro cizí jméno — ověř začátek jména.
        val plausible = fuzzy.getOrNull()?.let {
            it.name.take(4).equals(parsed.nameGuess.take(4), ignoreCase = true) ||
                it.name.substringBefore(" // ").length.let { l -> kotlin.math.abs(l - parsed.nameGuess.length) <= 3 }
        } ?: false
        val byName = if (plausible) fuzzy.getOrThrow() else {
            // Cizojazyčná karta: hledej podle tištěného jména v jiném jazyce, pak podle rohu.
            lookupForeignName(parsed.nameGuess).getOrNull()?.let { return@runCatching it }
            fuzzy.getOrNull() ?: return@runCatching lookupByCorner(rawText, strict = true).getOrElse { throw fuzzy.exceptionOrNull()!! }
        }

        // Zkus upřesnit edici podle set kódu + čísla z fotky.
        val set = parsed.setCode
        val number = parsed.collectorNumber
        if (set != null && number != null) {
            runCatching {
                scryfall.cardBySetAndNumber(set.lowercase(Locale.ROOT), number)
            }.getOrNull()?.let { print ->
                if (sameCard(print.name, byName.name)) return@runCatching print
            }
        }
        byName
    }


    /** Oficiální rulings ke kartě (ze Scryfallu). */
    suspend fun rulings(scryfallId: String): Result<List<String>> = runCatching {
        scryfall.rulings(scryfallId).data.mapNotNull { r ->
            val c = r.comment ?: return@mapNotNull null
            if (r.publishedAt != null) "• $c  (${r.publishedAt})" else "• $c"
        }
    }

    /** Vyhledání karet podle jména (pro ruční přidání). */
    suspend fun searchByName(query: String): Result<List<ScryfallCard>> = runCatching {
        require(query.trim().length >= 2) { tr("Zadej aspoň 2 znaky") }
        scryfall.search(
            query = query.trim(),
            order = "name",
            unique = "cards",
        ).data
    }

    /** Všechny tisky (edice) dané karty — pro ruční výběr správné edice. */
    suspend fun printsOf(cardName: String): Result<List<ScryfallCard>> = runCatching {
        scryfall.search(
            query = "!\"$cardName\"",
            order = "released",
            unique = "prints",
        ).data
    }

    /** Stáhne základní zemi podle jména a přidá do sbírky; vrátí její id. */
    suspend fun addBasicLandToCollection(landName: String): String? = runCatching {
        val card = scryfall.cardByExactName(landName)
        val existing = dao.findById(card.id)
        if (existing == null) {
            val local = card.bestImageUrl?.let { downloadImage(it, card.id) }
            dao.upsert(card.toCollectionCard().copy(localImagePath = local))
        }
        card.id
    }.getOrNull()

    /** Playground — prozkoumané karty. */
    val playground: Flow<List<CollectionCard>> = dao.observePlayground()

    suspend fun addToPlayground(card: ScryfallCard) {
        val e = dao.findById(card.id)
        if (e != null) { dao.setPlayground(card.id, true); return }
        val local = card.bestImageUrl?.let { downloadImage(it, card.id) }
        dao.upsert(card.toCollectionCard().copy(localImagePath = local, owned = false, wishlist = false, playground = true, quantity = 0))
    }

    /** Odebere z playgroundu; karta, která jinde není, se smaže úplně. */
    suspend fun removeFromPlayground(c: CollectionCard) {
        if (!c.owned && !c.wishlist && c.quantity <= 0) dao.delete(c.scryfallId) else dao.setPlayground(c.scryfallId, false)
    }

    /** Nezařazené karty (draft / rozpracované, např. pool limited balíku). */
    val unsorted: Flow<List<CollectionCard>> = dao.observeUnsorted()

    /** Karty na wishlistu (chci je). */
    val wishlist: Flow<List<CollectionCard>> = dao.observeWishlist()

    suspend fun addToCollection(card: ScryfallCard) {
        val existing = dao.findById(card.id)
        when {
            existing == null -> {
                // Stáhni náhled lokálně, ať se zobrazuje spolehlivě i offline.
                val local = card.bestImageUrl?.let { downloadImage(it, card.id) }
                dao.upsert(card.toCollectionCard().copy(localImagePath = local, owned = true))
            }
            !existing.owned -> dao.setOwned(card.id, true)
            else -> dao.bumpQuantity(card.id, 1)
        }
    }

    /**
     * Hromadně dohledá karty podle jmen (Scryfall /cards/collection, po 75).
     * Vrací nalezené karty v pořadí vstupu a seznam jmen, která se nenašla.
     */
    suspend fun resolveNames(names: List<String>): Pair<Map<String, ScryfallCard>, List<String>> {
        val found = HashMap<String, ScryfallCard>()
        val unique = names.map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }
        for (chunk in unique.chunked(75)) {
            val res = runCatching {
                scryfall.collection(
                    com.example.antimarcipan.data.scryfall.CollectionRequest(
                        chunk.map { com.example.antimarcipan.data.scryfall.NameIdentifier(it) }
                    )
                ).data
            }.getOrDefault(emptyList())
            for (n in chunk) {
                val key = n.lowercase()
                res.firstOrNull { c ->
                    val cn = c.name.lowercase()
                    cn == key || cn.substringBefore(" // ") == key
                }?.let { found[key] = it }
            }
        }
        // Co nenašlo přesné jméno, zkusit fuzzy po jednom.
        for (n in unique) {
            val key = n.lowercase()
            if (key in found) continue
            runCatching { scryfall.cardByFuzzyName(n) }.getOrNull()?.let { found[key] = it }
        }
        return found to unique.filter { it.lowercase() !in found }
    }

    /** Uloží kartu jako „nezařazenou“ (není ve sbírce ani na wishlistu) — např. pool draftu. */
    suspend fun ensureUnsorted(card: ScryfallCard) {
        val e = dao.findById(card.id)
        if (e != null) {
            if (!e.owned && !e.wishlist) dao.bumpQuantity(card.id, 1)
            return
        }
        val local = card.bestImageUrl?.let { downloadImage(it, card.id) }
        dao.upsert(card.toCollectionCard().copy(localImagePath = local, owned = false, wishlist = false, quantity = 1))
    }

    /** Přidá [qty] kusů karty do sbírky (nezařazená → vlastněná). */
    suspend fun addOwned(scryfallId: String, qty: Int) {
        val e = dao.findById(scryfallId) ?: return
        if (e.owned) dao.bumpQuantity(scryfallId, qty)
        else dao.upsert(e.copy(owned = true, quantity = qty))
    }

    suspend fun setNote(scryfallId: String, note: String?) = dao.setNote(scryfallId, note?.trim()?.ifBlank { null })

    /** Najde kartu podle jména a dá ji na wishlist s poznámkou. Vrací jméno karty. */
    suspend fun addToWishlistByName(name: String, note: String?): Result<String> = runCatching {
        val card = scryfall.cardByExactName(name.substringBefore(" //").trim())
        addToWishlist(card)
        if (!note.isNullOrBlank()) {
            val prev = dao.findById(card.id)?.note
            setNote(card.id, listOfNotNull(prev?.takeIf { it.isNotBlank() && !it.contains(note) }, note).joinToString("\n"))
        }
        card.name
    }

    suspend fun addToWishlist(card: ScryfallCard) {
        val existing = dao.findById(card.id)
        if (existing == null) {
            val local = card.bestImageUrl?.let { downloadImage(it, card.id) }
            dao.upsert(card.toCollectionCard().copy(localImagePath = local, owned = false, wishlist = true))
        } else {
            dao.setWishlist(card.id, true)
        }
    }

    suspend fun remove(scryfallId: String) {
        // Odebrání ze sbírky: když je i na wishlistu, jen zrušíme vlastnění.
        val existing = dao.findById(scryfallId)
        if (existing?.wishlist == true) {
            dao.setOwned(scryfallId, false)
        } else {
            File(appContext.filesDir, "card_images/$scryfallId.jpg").delete()
            dao.delete(scryfallId)
        }
    }

    /**
     * Změní tisk (edici) karty ve sbírce: nová karta převezme počet kusů
     * i příznaky, odkazy v balících se přepojí a starý záznam zmizí.
     */
    suspend fun changePrinting(old: CollectionCard, newCard: ScryfallCard) {
        if (newCard.id == old.scryfallId) return
        val existingNew = dao.findById(newCard.id)
        if (existingNew == null) {
            val local = newCard.bestImageUrl?.let { downloadImage(it, newCard.id) }
            dao.upsert(
                newCard.toCollectionCard().copy(
                    localImagePath = local,
                    quantity = old.quantity,
                    owned = old.owned,
                    wishlist = old.wishlist,
                    addedAt = old.addedAt,
                )
            )
        } else {
            dao.upsert(
                existingNew.copy(
                    quantity = existingNew.quantity + old.quantity,
                    owned = existingNew.owned || old.owned,
                    wishlist = existingNew.wishlist || old.wishlist,
                )
            )
        }
        dao.repointDeckCards(old.scryfallId, newCard.id)
        dao.deleteDeckRefs(old.scryfallId)
        dao.repointCommander(old.scryfallId, newCard.id)
        File(appContext.filesDir, "card_images/${old.scryfallId}.jpg").delete()
        dao.delete(old.scryfallId)
    }

    /** Označí kartu jako vlastněnou (přesun z wishlistu do sbírky). */
    suspend fun markOwned(scryfallId: String) {
        val e = dao.findById(scryfallId) ?: return
        if (e.quantity <= 0) dao.upsert(e.copy(owned = true, quantity = 1, playground = false))
        else { dao.setOwned(scryfallId, true); dao.setPlayground(scryfallId, false) }
    }

    suspend fun removeFromWishlist(scryfallId: String) {
        val existing = dao.findById(scryfallId)
        if (existing?.owned == true) {
            dao.setWishlist(scryfallId, false)
        } else {
            File(appContext.filesDir, "card_images/$scryfallId.jpg").delete()
            dao.delete(scryfallId)
        }
    }

    /** Dostáhne chybějící náhledy u karet, které je ještě nemají lokálně. */
    suspend fun backfillImages() {
        // Po obnově zálohy (i z jiné instalace) srovnat cesty k obrázkům a dostáhnout chybějící.
        withContext(Dispatchers.IO) {
            val dir = File(appContext.filesDir, "card_images")
            for (c in dao.cardsWithImageUrl()) {
                val f = File(dir, "${c.scryfallId}.jpg")
                if (f.exists() && f.length() > 0) {
                    if (c.localImagePath != f.absolutePath) dao.setLocalImage(c.scryfallId, f.absolutePath)
                } else if (c.localImagePath != null) {
                    dao.clearLocalImage(c.scryfallId)
                }
            }
        }
        val missing = dao.cardsWithoutLocalImage()
        for (c in missing) {
            val url = c.imageUrl ?: continue
            val path = downloadImage(url, c.scryfallId) ?: continue
            dao.setLocalImage(c.scryfallId, path)
        }
    }

    private suspend fun downloadImage(url: String, id: String): String? =
        withContext(Dispatchers.IO) {
            runCatching {
                val dir = File(appContext.filesDir, "card_images").apply { mkdirs() }
                val out = File(dir, "$id.jpg")
                if (out.exists() && out.length() > 0) return@runCatching out.absolutePath
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "Grimoar/0.1")
                    .build()
                imageClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@runCatching null
                    val body = resp.body ?: return@runCatching null
                    body.byteStream().use { input -> out.outputStream().use { input.copyTo(it) } }
                }
                out.absolutePath
            }.getOrNull()
        }

    private fun sameCard(a: String, b: String): Boolean {
        fun norm(s: String) = s.lowercase(Locale.ROOT).substringBefore("//").trim()
        return norm(a) == norm(b)
    }
}
