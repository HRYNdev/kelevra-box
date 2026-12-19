package io.nekohasekai.sfa.bg

import android.os.SystemClock
import io.nekohasekai.sfa.bg.path.HonestProbe
import org.json.JSONObject
import kotlin.concurrent.thread

/**
 * «Ленивый Дом по живому пути» (19.12.2026, разбор `shema-vhod-tem-zhe-tunnelem.md`, вариант Г).
 *
 * Эндпоинт «Дом» (WireGuard через detour на вход с порталом) раньше жил в стартовом конфиге ядра, и если
 * выбранный портал (fi-1) не отвечал при смене сети, старт ядра вместе с tun висел ~150 с
 * (`start outbound/wireguard[Дом] take too much time`). Теперь:
 *  - любая сборка ядра идёт БЕЗ «Дома» ([BoxService.effectiveConfig] берёт его только по запросу этого объекта);
 *  - сразу после удачной сборки поток «dom-lazy» проверяет порталы пробными входами и добавляет «Дом»
 *    пересборкой на тот портал, который доказанно жив сейчас;
 *  - пока VPN включён и «Дом» разрешён пультом, «Дом» поднимается всегда: повторы без сдачи, пауза
 *    растёт 2→30 с и выше 30 с не поднимается; оба портала мертвы — ждём и пробуем дальше;
 *  - портал «Дома» умер позже — «Дом» переводится на живой;
 *  - пересборка с «Домом» дольше 10 с — откат на конфиг без «Дома» и новый заход позже;
 *  - собственная пересборка новых заходов не будит: лишняя пересборка ровно одна на каждую сборку ядра
 *    по другой причине (смена сети, самоподъём, комната), петли нет.
 */
object VhodDomoyLenivyy {
    private const val TAG = "KelevraDomLeniv"

    /** Дольше — «Дом» тянет подъём за собой, откатываемся на конфиг без него. */
    const val SROK_SBORKI_MS = 10_000L

    /** Ожидание ответа пробы портала. */
    private const val PROBA_MS = 4_000

    /** Живому «Дому» портал перепроверяем так часто. */
    private const val SLEZHENIE_MS = 45_000L

    /** Лестница пауз между неудачными заходами, секунды; последняя ступень — потолок. */
    private val PAUZY_S = longArrayOf(2, 4, 8, 15, 30)

    interface Host {
        /** Ядро поднято, не погашено и не останавливается. */
        fun gotovo(): Boolean

        /** Конфиг, который ядро исполняет сейчас. */
        fun konfig(): String?

        /**
         * Пересобрать ядро: [portal] — «Дом» на этот выход, null — без «Дома».
         * @return миллисекунды пересборки, -1 — ядро не поднялось, null — сейчас нельзя (комната и т.п.).
         */
        fun peresobrat(portal: String?): Long?
    }

    @Volatile
    var host: Host? = null

    /** Портал, который просит собрать нынешняя пересборка (только на время [Host.peresobrat]). */
    @Volatile
    private var zaprosPortal: String? = null

    @Volatile
    private var svoyaSborka = false

    /** Портал «Дома» в конфиге последней сборки (null — без «Дома»). */
    @Volatile
    private var sobrannyy: String? = null

    /** Портал «Дома» в исполняемом сейчас конфиге. */
    @Volatile
    private var vYadre: String? = null

    private val zamok = Any()
    private val budilnik = java.util.concurrent.Semaphore(0)

    @Volatile
    private var razbudit = false

    @Volatile
    private var potok: Thread? = null

    /** effectiveConfig: «Дом» кладём, только если эту сборку заказал сам объект. */
    fun portalDlyaSborki(): String? {
        sobrannyy = null
        return zaprosPortal
    }

    fun otmetitSobrannyy(portal: String) {
        sobrannyy = portal
    }

    /** Из [BoxService.startCore] после удачного старта ядра. */
    fun yadroSobrano(reason: String) {
        vYadre = sobrannyy
        if (svoyaSborka) return
        // Ядро собрано по другой причине — оно без «Дома», его надо вернуть.
        if (VhodDomoy.vklyuchen()) {
            KLog.i(TAG, "ядро собрано ($reason) без «Дома» — проверю порталы и добавлю")
            zapustit()
        }
    }

    internal fun zayavka(portal: String?) {
        zaprosPortal = portal
        svoyaSborka = true
    }

    internal fun konecZayavki() {
        zaprosPortal = null
        svoyaSborka = false
    }

    private fun zapustit() {
        synchronized(zamok) {
            razbudit = true
            budilnik.release()
            val t = potok
            if (t != null && t.isAlive) return
            potok = thread(name = "dom-lazy", isDaemon = true) { tsikl() }
        }
    }

    private fun spat(ms: Long) {
        if (razbudit) return
        runCatching { budilnik.tryAcquire(ms, java.util.concurrent.TimeUnit.MILLISECONDS) }
    }

    private fun nuzhen(): Boolean = VhodDomoy.dlyaKonfiga() != null

    private fun tsikl() {
        KLog.i(TAG, "поток «Дома» запущен")
        var neudach = 0
        var mertvyy = 0
        var poslednyyZhivoy: String? = null
        while (true) {
            val h = host
            if (h == null || !BoxService.zhiva) break
            razbudit = false
            budilnik.drainPermits()
            if (!nuzhen()) {
                spat(15_000)
                continue
            }
            if (!h.gotovo()) {
                spat(1_000)
                continue
            }
            val konfig = h.konfig()
            val b = VhodDomoy.blok()
            if (konfig == null || b == null) {
                spat(1_000)
                continue
            }
            val portaly = portalyKonfiga(konfig, b)
            val seychas = vYadre
            if (seychas == null) {
                // «Дома» в ядре нет — найти живой портал и добавить.
                val vybor = naitiZhivoy(konfig, portaly, poslednyyZhivoy)
                if (vybor == null) {
                    neudach++
                    val p = pauza(neudach)
                    KLog.w(TAG, "порталы не отвечают (${portaly.joinToString { it.first }}) — «Дома» пока нет, жду ${p / 1000} с (заход $neudach)")
                    spat(p)
                    continue
                }
                poslednyyZhivoy = vybor.first
                val zanyato = h.peresobrat(vybor.first)
                when {
                    zanyato == null -> {
                        KLog.i(TAG, "пересборка с «Домом» сейчас нельзя (комната/остановка) — жду")
                        spat(5_000)
                    }
                    zanyato < 0 -> {
                        neudach++
                        KLog.w(TAG, "ядро с «Домом» не поднялось — возвращаю без «Дома» (заход $neudach)")
                        otkat(h)
                        spat(pauza(neudach))
                    }
                    zanyato > SROK_SBORKI_MS -> {
                        neudach++
                        KLog.w(TAG, "пересборка с «Домом» через ${vybor.first} заняла $zanyato мс (> ${SROK_SBORKI_MS} мс) — откат на конфиг без «Дома», новый заход позже")
                        otkat(h)
                        spat(maxOf(pauza(neudach), 10_000))
                    }
                    else -> {
                        KLog.i(TAG, "«Дом» поднят через ${vybor.first}: пересборка $zanyato мс (заход ${neudach + 1})")
                        neudach = 0
                        mertvyy = 0
                    }
                }
            } else {
                // «Дом» стоит — следим за его порталом.
                spat(SLEZHENIE_MS)
                if (razbudit) continue
                if (vYadre != seychas) continue
                val zhivoy = proba(konfig, seychas)
                if (zhivoy != false) {
                    mertvyy = 0
                    continue
                }
                if (++mertvyy < 2) continue
                val drugoy = portaly.firstOrNull { it.first != seychas }
                val vybor = drugoy?.let { if (proba(konfig, it.first) != false) it else null }
                if (vybor == null) {
                    KLog.w(TAG, "портал «Дома» $seychas не отвечает, запасного живого нет — оставляю, жду")
                    mertvyy = 0
                    continue
                }
                KLog.w(TAG, "портал «Дома» $seychas умер — перевожу на ${vybor.first}")
                mertvyy = 0
                val z = h.peresobrat(vybor.first)
                if (z == null || z < 0 || z > SROK_SBORKI_MS) {
                    KLog.w(TAG, "перевод на ${vybor.first} не удался (${z ?: "нельзя"} мс) — откат без «Дома»")
                    if (z != null) otkat(h)
                    spat(10_000)
                } else {
                    poslednyyZhivoy = vybor.first
                    KLog.i(TAG, "«Дом» переведён на ${vybor.first}: пересборка $z мс")
                }
            }
        }
        KLog.i(TAG, "поток «Дома» закончен")
    }

    private fun otkat(h: Host) {
        val r = h.peresobrat(null)
        KLog.i(TAG, "откат без «Дома»: ${if (r == null) "нельзя сейчас" else "$r мс"}")
    }

    private fun pauza(neudach: Int): Long = PAUZY_S[minOf(maxOf(neudach, 1) - 1, PAUZY_S.size - 1)] * 1000

    /** Теги выходов порталов в порядке блока. Пусто — порталов в профиле нет ([VhodDomoyPatch.vyhodMosta]). */
    private fun portalyKonfiga(konfig: String, b: VhodDomoyBlok): List<Pair<String, String>> {
        val root = runCatching { JSONObject(konfig) }.getOrNull() ?: return emptyList()
        return VhodDomoyPatch.portalTegi(root, b.portaly).map { it to it }
    }

    /** true жив, false мёртв, null — мерить нечем. */
    private fun proba(konfig: String, teg: String): Boolean? {
        val vhody = AutoModeExits.probeEntries(konfig)
        // Пробные входы привязаны к ГРУППАМ выходов («Финляндия»), а портал «Дома» — тег узла
        // в группе («Финляндия · XHTTP»). Без перехода к группе проба «не измерена» всегда,
        // и мёртвый портал считался живым (стенд 19.12: пересборка 41 с + откат 51 с).
        val vhod = vhody[teg] ?: gruppaVyhoda(konfig, teg)?.let { vhody[it] }
        val m = HonestProbe.measure(vhod, teg, timeoutMillis = PROBA_MS, enforceMinTimeout = false)
        return if (!m.measured) null else m.live
    }

    /** Тег группы urltest, в которую входит выход [teg]; нет такой — null. */
    private fun gruppaVyhoda(konfig: String, teg: String): String? {
        val root = runCatching { JSONObject(konfig) }.getOrNull() ?: return null
        val outs = root.optJSONArray("outbounds") ?: return null
        for (i in 0 until outs.length()) {
            val o = outs.optJSONObject(i) ?: continue
            if (o.optString("type") != "urltest") continue
            val members = o.optJSONArray("outbounds") ?: continue
            for (j in 0 until members.length()) {
                if (members.optString(j) == teg) return o.optString("tag").takeIf { it.isNotBlank() }
            }
        }
        return null
    }

    /**
     * Первый живой портал: сначала тот, что был живым в прошлый раз, потом порядок блока.
     * Мерить нечем ни у одного (проб нет) — берём первый без доказательства: откат на 10 с страхует.
     */
    private fun naitiZhivoy(konfig: String, portaly: List<Pair<String, String>>, prezhniy: String?): Pair<String, String>? {
        if (portaly.isEmpty()) return VhodDomoyPatch.PORTAL_PO_UMOLCHANIYU to ""
        val poryadok = portaly.sortedBy { if (it.first == prezhniy) 0 else 1 }
        var vseNeizmerimy = true
        for (p in poryadok) {
            val t0 = SystemClock.elapsedRealtime()
            val z = proba(konfig, p.first)
            KLog.i(TAG, "портал ${p.first}: ${when (z) { true -> "жив"; false -> "мёртв"; null -> "не измерен" }} (${SystemClock.elapsedRealtime() - t0} мс)")
            if (z == true) return p
            if (z != null) vseNeizmerimy = false
        }
        return if (vseNeizmerimy) poryadok.first() else null
    }
}
