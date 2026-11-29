package io.nekohasekai.sfa.bg

import io.nekohasekai.sfa.bg.pult.Pult

import android.content.Context
import android.os.Environment
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.Kelevra
import io.nekohasekai.sfa.ZapasnoyPut
import io.nekohasekai.sfa.database.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.GZIPOutputStream

/**
 * Суточная отправка логов телефона разработчику.
 *
 * Зачем. Разбирать жалобы вроде «сам включается» можно было только с телефоном в руках
 * и кабелем — три реальных эпизода 28.08.2026 разобрать было уже нечем. Теперь раз в
 * сутки, в конце дня, всё новое уезжает на свой же сервер.
 *
 * Откуда берутся файлы. Основной источник — **свой журнал приложения** ([AppLog]): его
 * пишет само приложение в собственный каталог, разрешений это не требует, и поэтому
 * работает на всех телефонах семьи одинаково. Раньше основным (и единственным)
 * источником была папка /sdcard/Download/kelevra-logs, куда пишет внешний adb-шелл;
 * её файлы принадлежат шеллу, и на Android 11+ приложение читает их только с «Доступом
 * ко всем файлам», который выдаётся руками в системных настройках. Обычный человек
 * туда не пойдёт — а логи нужны со всех устройств. Теперь эта папка
 * осталась **дополнительным** источником: она приезжает, только если её реально видно
 * (телефон разработчика, где разрешение выдано), а если не видно — молча пропускается,
 * без единого требования к человеку. Сама запись через adb при этом не трогается вовсе.
 *
 * Что важно в устройстве:
 *  - Ходит ровно в конце дня (около 23:30 по местному), а не «через 24 часа после
 *    установки»: сутки должны быть уже прожиты, иначе вечерние эпизоды уедут только
 *    завтра. Начальная задержка считается до ближайшего 23:30.
 *  - Один и тот же кусок не уходит дважды. По каждому файлу помним размер, отметку
 *    времени, отпечаток начала и сколько байт уже отправлено; в следующий раз берём
 *    только хвост. Ротация переносит содержимое в файл с другим именем — такой файл
 *    узнаётся по отпечатку начала, а не по имени, и досылается ровно с того места,
 *    докуда ушёл под прежним именем (см. [uzheOtpravleno]).
 *  - Локально ничего не удаляется: ротация и своя, и внешняя уже работают сами.
 *  - Пустой архив не отправляется вовсе.
 *  - Больше 20 МБ не отправляем: части складываются от самых свежих к старым и
 *    обрезаются по достижении потолка.
 */
object LogUploadWork {
    private const val TAG = "KelevraLogUpload"
    private const val WORK_NAME = "KelevraLogUpload"

    // Отдельное имя для отправки по просьбе сервера: суточное расписание при этом
    // не сдвигается (см. otpravitSeychas).
    private const val WORK_NAME_PO_PROSBE = "KelevraLogUploadPoProsbe"

    /** Повтор после неудачи: своя очередь, чтобы не сдвигать часовое расписание. */
    private const val WORK_NAME_POVTOR = "KelevraLogUploadPovtor"

    /** Конец дня по местному времени: сутки прожиты, человек ещё не спит. */
    private const val SEND_HOUR = 23
    private const val SEND_MINUTE = 30

    /** Потолок одной отправки. Больше — режем по самым свежим логам. */
    private const val MAX_ARCHIVE_BYTES = 20 * 1024 * 1024

    /** Повтор не чаще раза в час и не дольше суток. */
    private val RETRY_MIN_MILLIS = TimeUnit.HOURS.toMillis(1)

    /** Через сколько повторять неудачную отправку. Меньше часа, иначе повтор бесполезен. */
    private val POVTOR_PAUSE_MILLIS = TimeUnit.MINUTES.toMillis(7)
    private val RETRY_GIVE_UP_MILLIS = TimeUnit.DAYS.toMillis(1)

    /**
     * После скольких подряд отказов ПО ОДНОМУ И ТОМУ ЖЕ хвосту считаем его безнадёжным.
     *
     * Протокол сервера не отличает «сеть моргнула» от «архив отвергнут навсегда»: ответ
     * в обоих случаях — просто не-200 или {"ok":false}, без отдельного кода для порчи.
     * Поэтому единственный признак — повтор: тот же самый набор (файл, смещение, длина)
     * отвергается заново уже после экспоненциального бэкоффа (1ч → 2ч → 4ч), то есть за
     * первые часы это уже не короткий сетевой сбой. Три раза — компромисс между «не
     * похоронить кусок из-за одной неудачной попытки» и «не долбиться сутками в битый
     * архив, блокируя все следующие»: раньше без этого один битый хвост не пускал
     * вообще ничего нового, пока WorkManager час за часом пересобирал тот же файл.
     */
    private const val STUCK_LIMIT = 3

    /** Свой журнал: приложение пишет его само, разрешений не требует. Основной источник. */
    private val ownLogsDir: File
        get() = AppLog.dir(Application.application)

    /**
     * Отчёты о падениях: каждое падение — своя папка с `go.log`, `jvm.log` и метаданными.
     *
     * Их пишет [CrashReportManager] (и [OOMReportManager] рядом), и до сих пор они
     * оставались лежать на телефоне: посылку собирали только из плоских каталогов, а
     * отчёты лежат на уровень глубже. Ровно поэтому «ядро упало» разбиралось только с
     * телефоном в руках — при том что отчёт уже был написан.
     */
    private val reportRoots: List<File>
        get() {
            val working = Application.application.getExternalFilesDir(null) ?: return emptyList()
            return listOf(File(working, "crash_reports"), File(working, "oom_reports"))
        }

    /**
     * Внешняя папка, куда пишет adb-шелл на телефоне разработчика. Дополнительный
     * источник: заводится не приложением, читается только если система это позволила.
     */
    private val downloadLogsDir: File
        get() = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "kelevra-logs",
        )

    /**
     * Откуда собираем посылку. Свой каталог — всегда. Внешний — только если он реально
     * читается: без «Доступа ко всем файлам» на Android 11+ `listFiles` вернёт null, и
     * папка просто не попадёт в список. Ни ошибки, ни требования к человеку из этого не
     * следует — своего журнала для разбора достаточно.
     */
    internal fun sourceDirs(own: File, download: File): List<File> {
        val dirs = mutableListOf(own)
        val downloadReadable = runCatching {
            download.isDirectory && download.listFiles() != null
        }.getOrDefault(false)
        if (downloadReadable) dirs += download
        return dirs
    }

    /**
     * Что взять из отчётов о падениях.
     *
     * Берём только текст разбора и метаданные: `go.log`, `jvm.log`, `metadata.json`,
     * `configuration.json`. Дампы памяти (профили из oom_reports) не берём — они
     * мегабайтные, читаются только специальным инструментом и утопили бы посылку.
     */
    private val REPORT_FILES = setOf("go.log", "jvm.log", "metadata.json", "configuration.json")

    /** Отчёт не может быть больше этого: защита от неожиданно распухшего файла. */
    private const val MAX_REPORT_BYTES = 2L * 1024 * 1024

    /**
     * Куски из отчётов о падениях. Имя куска всегда несёт папку отчёта («20260828-231045
     * /go.log»): один и тот же `go.log` бывает у каждого падения, и без папки отметки
     * одного затирали бы другой.
     */
    internal fun collectReports(roots: List<File>, marks: Map<String, Mark>): List<Part> {
        val parts = mutableListOf<Part>()
        for (root in roots) {
            val reports = runCatching { root.listFiles() }.getOrNull()?.filter { it.isDirectory } ?: continue
            for (report in reports) {
                val files = runCatching { report.listFiles() }.getOrNull()
                    ?.filter { it.isFile && it.name in REPORT_FILES && it.length() in 1..MAX_REPORT_BYTES }
                    ?: continue
                for (file in files) {
                    val label = "${report.name}/${file.name}"
                    val size = file.length()
                    val sent = marks[label]?.sent ?: 0L
                    // Отчёт пишется один раз и больше не меняется: отправили — забыли.
                    if (sent >= size) continue
                    parts += Part(file, label, sent, size - sent, file.lastModified())
                }
            }
        }
        return parts
    }

    /** Пишется ли свой журнал. Показывается человеку в настройках. */
    fun logsAvailable(): Boolean = runCatching {
        val dir = ownLogsDir
        dir.isDirectory && (dir.listFiles()?.isNotEmpty() ?: false)
    }.getOrDefault(false)

    /**
     * Ставит суточную задачу. Зовётся при каждом запуске приложения: WorkManager сам
     * сведёт повторные постановки в одну.
     *
     * Выключателя у отправки нет по решению от 31.08.2026: пункт отключения в настройках
     * только сбивал бы с толку. Журнал уходит всегда: сеть доверенная, и без него
     * жалобы вроде «само включается» не разбираются вовсе.
     */
    fun schedule() {
        runCatching { schedule0() }.onFailure { KLog.w(TAG, "не удалось поставить отправку логов", it) }
        // Часовой отсчёт начинается от постановки, то есть после перезапуска приложения
        // первый журнал уезжал только через час. 12.09.2026 после убийства приложения
        // системой так и вышло: процесс поднялся в 15:29, а журнал поехал вечером.
        // Если давно не отправляли — отправляем сразу, не дожидаясь круга.
        val davno = System.currentTimeMillis() - Settings.logUploadLastOk
        if (davno > TimeUnit.HOURS.toMillis(1)) otpravitSeychas("давно не отправляли")
    }

    /**
     * Отправить журнал СЕЙЧАС, по просьбе сервера.
     *
     * Зачем. Расписание отправляет журнал раз в сутки в 23:30, а жалоба приходит днём:
     * к ночи подробностей того часа уже нет, ротация их вытесняет. На сервере просьба
     * написана с 09.09.2026, но клиент про неё не знал вовсе.
     *
     * Отдельным именем работы, а не через периодическую: та привязана к своему времени,
     * и дёргать её вручную значило бы сдвигать суточное расписание всем.
     *
     * Повторяется, если сеть недоступна: сама задача разбирает исход и просит повтор, а
     * метку просьбы сервер снимает только по факту приёма файла.
     */
    fun otpravitSeychas(prichina: String = "по просьбе сервера", srazu: Boolean = false, zaderzhkaMs: Long = 0L) {
        runCatching {
            val wm = WorkManager.getInstance(Application.application)
            // Команда пульта: прошлая просьба могла застрять в откате WorkManager (час и больше) —
            // KEEP тогда молча проглотил бы команду. Ждущую заменяем, идущую не трогаем.
            val idet = srazu && runCatching {
                wm.getWorkInfosForUniqueWork(WORK_NAME_PO_PROSBE).get()
                    .any { it.state == androidx.work.WorkInfo.State.RUNNING }
            }.getOrDefault(false)
            wm.enqueueUniqueWork(
                WORK_NAME_PO_PROSBE,
                if (srazu && !idet) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                OneTimeWorkRequest.Builder(UploadTask::class.java)
                    .setConstraints(
                        Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
                    )
                    .setBackoffCriteria(
                        BackoffPolicy.EXPONENTIAL,
                        RETRY_MIN_MILLIS,
                        TimeUnit.MILLISECONDS,
                    )
                    .setInitialDelay(zaderzhkaMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
                    .build(),
            )
            KLog.i(TAG, "журнал $prichina: поставлен в очередь" + if (zaderzhkaMs > 0) " (через ${zaderzhkaMs / 1000} с)" else "")
        }.onFailure { KLog.w(TAG, "журнал $prichina не поставился", it) }
    }

    /**
     * Повтор после неудачной отправки — отдельной одноразовой работой.
     *
     * Своим именем, чтобы не толкаться ни с суточным расписанием, ни с просьбой сервера,
     * и с политикой KEEP: пока один повтор ждёт своего часа, второй не нужен.
     */
    private fun povtorPozzhe() {
        runCatching {
            WorkManager.getInstance(Application.application).enqueueUniqueWork(
                WORK_NAME_POVTOR,
                ExistingWorkPolicy.KEEP,
                OneTimeWorkRequest.Builder(UploadTask::class.java)
                    .setConstraints(
                        Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
                    )
                    .setInitialDelay(Pult.long("zhurnal.povtor_pause_millis", POVTOR_PAUSE_MILLIS), TimeUnit.MILLISECONDS)
                    .build(),
            )
            KLog.i(TAG, "отправка не удалась — повтор через ${Pult.long("zhurnal.povtor_pause_millis", POVTOR_PAUSE_MILLIS) / 60000} мин, часовое расписание не трогаю")
        }.onFailure { KLog.w(TAG, "повтор отправки не поставился", it) }
    }

    private const val WORK_NAME_CHASTO = "KelevraLogUploadChasto"

    /** Ритм «часто» — разбор живой беды (`zhurnal.chasto_do`, PULT.md). */
    private const val CHASTO_MINUT = 10L

    /** Период отправки: 60 минут, как раньше, или значение пульта. */
    internal fun periodMinut(): Long = io.nekohasekai.sfa.bg.pult.Pult.long("zhurnal.otpravka_min", 60L)

    /** Пора ли слать часто: срок `zhurnal.chasto_do` ещё не прошёл. */
    internal fun chastoSeychas(chastoDoMs: Long?, nowMs: Long): Boolean = chastoDoMs != null && nowMs < chastoDoMs

    /**
     * Пульт поменял настройки журнала: переставить период и, если сервер просит часто,
     * начать цепочку по 10 минут. Цепочка сама гаснет по сроку ([UploadTask]).
     */
    fun posleSmenyPulta() {
        runCatching { schedule0() }.onFailure { KLog.w(TAG, "период журнала не переставился", it) }
        if (chastoSeychas(io.nekohasekai.sfa.bg.pult.Pult.vremya("zhurnal.chasto_do"), System.currentTimeMillis())) {
            sleduyushchiyChasto(0L)
        }
    }

    private fun sleduyushchiyChasto(zaderzhkaMinut: Long) {
        runCatching {
            WorkManager.getInstance(Application.application).enqueueUniqueWork(
                WORK_NAME_CHASTO,
                // Следующее звено встаёт за текущим, а не вместо него: REPLACE оборвал бы
                // работу, которая его и ставит.
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequest.Builder(UploadTask::class.java)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setInitialDelay(zaderzhkaMinut, TimeUnit.MINUTES)
                    .addTag(WORK_NAME_CHASTO)
                    .build(),
            )
        }.onFailure { KLog.w(TAG, "частая отправка не поставилась", it) }
    }

    private fun schedule0() {
        val manager = WorkManager.getInstance(Application.application)
        manager.enqueueUniquePeriodicWork(
            WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            // Раз в ЧАС, а не раз в сутки в 23:30.
            //
            // Почему поменяли (10.09.2026). Ночное расписание разбилось об очевидное:
            // телефон в это время может спать, а ноутбуки и вовсе выключены. Слова
            // ноутбуки и вовсе выключены. Тогда журнал не уезжает вовсе, и разбирать
            // жалобу нечем: у одного ноутбука журналов не было по несколько суток
            // именно поэтому.
            //
            // Дорого это не стоит: отправка ведёт отметку по каждому файлу и посылает
            // ТОЛЬКО новое, так что часовая посылка — килобайты. Первый запуск без
            // задержки: если журнал уже есть, он должен доехать сразу, а не через час.
            //
            // Период правится пультом (`zhurnal.otpravka_min`); WorkManager чаще 15 минут
            // периодику не крутит — меньшее значение он сам поднимет до 15.
            PeriodicWorkRequest.Builder(UploadTask::class.java, periodMinut(), TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
                )
                // Первая повторная попытка через час; дальше WorkManager сам разводит
                // их шире. Сутки ограничиваем отдельно, в самой задаче.
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, RETRY_MIN_MILLIS, TimeUnit.MILLISECONDS)
                .build(),
        )
    }

    /**
     * Сколько ждать до ближайшего 23:30 по местному времени.
     *
     * Больше не расписание, а страховка: с 10.09.2026 посылка уходит раз в час, и
     * ночной срок нужен только затем, чтобы у суточного добора была своя точка,
     * если часовые попытки почему-то все до одной не дошли.
     */
    internal fun millisUntilSendTime(now: Long = System.currentTimeMillis()): Long {
        val target = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, SEND_HOUR)
            set(Calendar.MINUTE, SEND_MINUTE)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= now) add(Calendar.DAY_OF_YEAR, 1)
        }
        return target.timeInMillis - now
    }

    /**
     * Что уже отправлено, по каждому файлу: сколько байт ушло и с какими размером и
     * отметкой времени файл был на тот момент.
     *
     * [dlinaOtpechatka] и [otpechatok] — CRC32 первых байт файла: по нему файл узнаётся
     * после ротации под любым именем. Ноль в длине — отметка старого образца (до 16.09.2026)
     * или отчёт о падении: такие сверяются по-старому, по имени и паре (размер, время).
     */
    internal data class Mark(
        val size: Long,
        val modified: Long,
        val sent: Long,
        val dlinaOtpechatka: Int = 0,
        val otpechatok: Long = 0L,
    )

    /** Сколько первых байт файла идёт в отпечаток. Начало журнала — строка с миллисекундами, не повторяется. */
    internal const val DLINA_OTPECHATKA = 4096

    /**
     * Сколько байт ЭТОГО файла уже ушло — по отметкам, а не по имени. Возвращает отметку,
     * от которой считать хвост, или null — не уходило ничего.
     *
     * Зачем. Раньше смещение бралось по имени файла. Ротация журнала переименовывает
     * `kelevra-app.log` в `.1`, а под именем `.1` лежала отметка ПРЕЖНЕГО `.1` — другого,
     * давно отправленного файла. Хвост недосланного головного считался от чужой отметки
     * и терялся: 16.09.2026 из посылки телефона выпал журнал приложения за 15:50–16:05 —
     * `kelevra-app.log.1` в посылку не попал вовсе, а головной приехал с нуля. Тем же путём
     * затиралась отметка давно отправленного хвоста, и `kelevra-core.log.2` уезжал
     * повторно целиком (10-я и 13-я посылки того же дня).
     *
     * Как узнаём. Отпечаток — CRC32 первых байт: переименование его не меняет, дописка в
     * конец тоже. Совпал отпечаток, и файл не короче отправленного — это тот самый файл,
     * хвост берём от его отметки, под каким бы именем она ни лежала. Совпадений несколько
     * (старая отметка под прежним именем и свежая под новым) — берём самую дальнюю.
     * Файл пересоздан или усох ниже отметки — это уже другой файл, шлём с нуля.
     *
     * [crcNachala] считает CRC32 первых N байт файла; снаружи, чтобы функция оставалась
     * чистой и проверялась без диска.
     */
    internal fun uzheOtpravleno(
        label: String,
        size: Long,
        modified: Long,
        marks: Map<String, Mark>,
        crcNachala: (Int) -> Long,
    ): Mark? {
        val poOtpechatku = marks.values
            .filter { it.dlinaOtpechatka > 0 && it.dlinaOtpechatka <= size && it.sent <= size }
            .filter { crcNachala(it.dlinaOtpechatka) == it.otpechatok }
            .maxByOrNull { it.sent }
        if (poOtpechatku != null) return poOtpechatku
        val svoya = marks[label]
        // Под этим именем уже помнится файл с отпечатком, и он не совпал — файл другой.
        if (svoya != null && svoya.dlinaOtpechatka > 0) return null
        // Дальше — отметки старого образца, без отпечатка: переходный случай, один раз
        // после обновления. Пара (размер, время) под любым именем — файл целиком ушёл.
        val staraya = marks.values.firstOrNull {
            it.dlinaOtpechatka == 0 && it.size == size && it.modified == modified
        }
        if (staraya != null) return Mark(size, modified, sent = size)
        if (svoya != null && size >= svoya.sent && modified >= svoya.modified) return svoya
        return null
    }

    /** CRC32 первых [dlina] байт файла; не прочитался — заведомо несовпадающее значение. */
    private fun crcFaila(file: File, dlina: Int): Long = runCatching {
        RandomAccessFile(file, "r").use { source ->
            val buffer = ByteArray(dlina)
            source.readFully(buffer)
            CRC32().apply { update(buffer) }.value
        }
    }.getOrDefault(-1L)

    private fun loadMarks(): MutableMap<String, Mark> {
        val raw = Settings.logUploadMarks
        if (raw.isBlank()) return mutableMapOf()
        return runCatching {
            val json = JSONObject(raw)
            val marks = mutableMapOf<String, Mark>()
            json.keys().forEach { name ->
                val item = json.optJSONObject(name) ?: return@forEach
                marks[name] = Mark(
                    size = item.optLong("size"),
                    modified = item.optLong("modified"),
                    sent = item.optLong("sent"),
                    dlinaOtpechatka = item.optInt("dlina"),
                    otpechatok = item.optLong("crc"),
                )
            }
            marks
        }.getOrDefault(mutableMapOf())
    }

    private fun saveMarks(marks: Map<String, Mark>) {
        val json = JSONObject()
        marks.forEach { (name, mark) ->
            json.put(
                name,
                JSONObject().apply {
                    put("size", mark.size)
                    put("modified", mark.modified)
                    put("sent", mark.sent)
                    if (mark.dlinaOtpechatka > 0) {
                        put("dlina", mark.dlinaOtpechatka)
                        put("crc", mark.otpechatok)
                    }
                },
            )
        }
        Settings.logUploadMarks = json.toString()
    }

    /**
     * Кусок одного файла, который надо отправить.
     *
     * [label] — имя куска в посылке и ключ, по которому помнится отправленное. Обычно
     * это просто имя файла; своё (kelevra-app.log) и внешнее (automode.log, events.log)
     * не пересекаются по построению, но если два источника всё же принесут одинаковое
     * имя — второму добавится имя его каталога, иначе отметки одного затирали бы другой.
     */
    internal data class Part(
        val file: File,
        val label: String,
        val offset: Long,
        val length: Long,
        val modified: Long,
        val dlinaOtpechatka: Int = 0,
        val otpechatok: Long = 0L,
    )

    /**
     * Итог сбора журналов: что слать ([parts]) и что уже ушло целиком ([uchteno], по
     * ТЕКУЩИМ именам). Второе нужно, чтобы отметка давно отправленного файла переехала
     * вслед за ним при ротации, а не затёрлась отметкой нового файла под прежним именем.
     */
    internal data class Sbor(val parts: List<Part>, val uchteno: Map<String, Mark>)

    /** Что нового появилось с прошлой удачной отправки — см. [collectLogs]. */
    internal fun collectParts(dirs: List<File>, marks: Map<String, Mark>): List<Part> =
        collectLogs(dirs, marks).parts

    /**
     * Что нового появилось с прошлой удачной отправки, по всем источникам сразу.
     *
     * Сколько уже ушло, решает [uzheOtpravleno] — по отпечатку начала файла, а не по имени:
     * после ротации хвост бывшего головного досылается из `.1` (из `.2`, если ротаций было
     * две), а целиком отправленное под новым именем повторно не уходит.
     */
    internal fun collectLogs(dirs: List<File>, marks: Map<String, Mark>): Sbor {
        val parts = mutableListOf<Part>()
        val uchteno = mutableMapOf<String, Mark>()
        val usedLabels = mutableSetOf<String>()
        for (dir in dirs) {
            val files = runCatching { dir.listFiles() }.getOrNull()
                ?.filter { it.isFile && it.length() > 0 }
                ?: continue
            for (file in files) {
                val label = if (usedLabels.add(file.name)) {
                    file.name
                } else {
                    "${dir.name}/${file.name}".also { usedLabels += it }
                }
                val size = file.length()
                val modified = file.lastModified()
                val crcCache = mutableMapOf<Int, Long>()
                val crc = { dlina: Int -> crcCache.getOrPut(dlina) { crcFaila(file, dlina) } }
                // Файл усох или сменился целиком — прошлое смещение к нему уже не относится.
                val offset = uzheOtpravleno(label, size, modified, marks, crc)?.sent ?: 0L
                val dlina = minOf(size, DLINA_OTPECHATKA.toLong()).toInt()
                if (size - offset <= 0) {
                    uchteno[label] = Mark(size, modified, sent = size, dlina, crc(dlina))
                    continue
                }
                parts += Part(file, label, offset, size - offset, modified, dlina, crc(dlina))
            }
        }
        // Самые свежие первыми: если упрёмся в потолок, обрежется старое, а не новое.
        return Sbor(parts.sortedByDescending { it.modified }, uchteno)
    }

    /**
     * Двигает отметки после удачной (или признанной безнадёжной) отправки.
     *
     * Сначала переносим под текущие имена отметки целиком ушедших файлов ([uchteno]),
     * потом ставим отметки отправленных кусков. Порядок важен: при ротации имя `.1`
     * переходит к новому файлу, и без переноса отметка прежнего `.1` пропала бы — а сам
     * он, уже `.2`, уехал бы ещё раз.
     */
    internal fun zapomnit(marks: MutableMap<String, Mark>, uchteno: Map<String, Mark>, taken: List<Part>) {
        marks.putAll(uchteno)
        taken.forEach { part ->
            marks[part.label] = Mark(
                size = part.offset + part.length,
                modified = part.modified,
                sent = part.offset + part.length,
                dlinaOtpechatka = part.dlinaOtpechatka,
                otpechatok = part.otpechatok,
            )
        }
    }

    /**
     * Складывает части в один gzip-поток. Внутри — обычный текст с разделителями,
     * чтобы на сервере хватило `gzip -d`: тар писать нечем, а zip это уже не gzip.
     */
    internal fun buildArchive(parts: List<Part>): Pair<ByteArray, List<Part>> {
        val raw = ByteArrayOutputStream()
        val taken = mutableListOf<Part>()
        // syncFlush=true: без него flush() не выталкивает сжатые байты, и потолок
        // считался бы по недосчитанному размеру.
        GZIPOutputStream(raw, true).use { gzip ->
            for (part in parts) {
                val head = "===== ${part.label} offset=${part.offset} bytes=${part.length} =====\n"
                gzip.write(head.toByteArray())
                RandomAccessFile(part.file, "r").use { source ->
                    source.seek(part.offset)
                    val buffer = ByteArray(64 * 1024)
                    var left = part.length
                    while (left > 0) {
                        val read = source.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                        if (read <= 0) break
                        gzip.write(buffer, 0, read)
                        left -= read
                    }
                }
                gzip.write("\n".toByteArray())
                gzip.flush()
                taken += part
                // Потолок считаем по уже сжатому: ровно столько уйдёт в сеть.
                if (raw.size() >= Pult.int("zhurnal.max_archive_bytes", MAX_ARCHIVE_BYTES)) {
                    KLog.i(TAG, "архив упёрся в потолок 20 МБ, старые логи в эту отправку не попали")
                    break
                }
            }
        }
        return raw.toByteArray() to taken
    }

    /**
     * Отпечаток конкретного хвоста: какие куски (файл, смещение, длина) в него вошли.
     * Тот же отпечаток на следующей попытке значит, что ни один байт не изменился —
     * значит, отказ бьёт в одно и то же место, а не в случайно другой набор.
     */
    internal fun signature(taken: List<Part>): String =
        taken.sortedBy { it.label }.joinToString("|") { "${it.label}:${it.offset}:${it.length}" }

    /**
     * Считает отказ по данному хвосту и решает, пора ли сдаться.
     *
     * Если отпечаток сменился (появились новые байты или другой набор файлов) —
     * счётчик стартует заново: это уже не та посылка, что отвергалась раньше.
     */
    private fun recordFailureAndCheckStuck(taken: List<Part>): Boolean {
        val sig = signature(taken)
        val count = if (Settings.logUploadStuckSignature == sig) Settings.logUploadStuckCount + 1 else 1
        Settings.logUploadStuckSignature = sig
        Settings.logUploadStuckCount = count
        return count >= Pult.int("zhurnal.stuck_limit", STUCK_LIMIT)
    }

    private fun clearStuckState() {
        Settings.logUploadStuckSignature = ""
        Settings.logUploadStuckCount = 0
    }

    /**
     * Чем кончилась отправка. Три исхода, а не два: «серверу сейчас плохо» — это не то же
     * самое, что «сервер разобрал посылку и отверг её».
     *
     * Различать пришлось потому, что счётчик безнадёжности (см. [STUCK_LIMIT]) выбрасывает
     * хвост после трёх отказов подряд. Наш сервер отвечает пятисотыми при нехватке места
     * под журналы и при сбое записи — состояния временные. Без этого различия семь часов
     * больного сервера (паузы 1ч + 2ч + 4ч) съедали бы совершенно целые логи, то есть ровно
     * ту беду, ради которой счётчик и заводился.
     */
    internal enum class ИсходОтправки {
        /** Сервер принял и подтвердил. */
        Принято,

        /** Сервер разобрал посылку и отказал по её содержимому: четырёхсотые либо «ok:false». */
        Отвергнуто,

        /** Сервер не в состоянии принять сейчас: пятисотые и всё неожиданное. Судить хвост нельзя. */
        ВременныйСбой,
    }

    /** Отправка. Успех — только когда сервер ответил {"ok":true}. */
    private fun upload(archive: ByteArray, host: String, deviceKey: String?): ИсходОтправки {
        val zagolovki = buildList {
            add("Content-Type" to "application/gzip")
            addAll(Kelevra.deviceHeaders())
            if (deviceKey != null) add("X-Device-Key" to deviceKey)
        }
        // Прямой путь, при сбое сети — через туннель: в комнате Телемоста приложение вне tun,
        // и под белым списком иностранная дверь напрямую не отвечает ([ZapasnoyPut.sluzhebnyj]).
        val (code, body) = ZapasnoyPut.sluzhebnyj(
            Kelevra.adresSeti("https://$host/logs"),
            { u ->
                val o = ZapasnoyPut.zaprosCherezTunnel(u, "POST", archive, zagolovki, connectMs = 20000, readMs = 60000)
                o.kod to o.telo
            },
        ) { u -> uploadPryamo(u, archive, zagolovki) }
        if (code in 500..599) {
            KLog.w(TAG, "серверу плохо: http $code — хвост не сужу, попробую позже")
            return ИсходОтправки.ВременныйСбой
        }
        if (code !in 200..299) {
            KLog.w(TAG, "сервер отказал: http $code")
            return ИсходОтправки.Отвергнуто
        }
        val ok = runCatching { JSONObject(body).optBoolean("ok") }.getOrDefault(false)
        return if (ok) ИсходОтправки.Принято else ИсходОтправки.Отвергнуто
    }

    /** Один прямой POST: код и тело ответа. Сбой сети — исключение. */
    private fun uploadPryamo(url: String, archive: ByteArray, zagolovki: List<Pair<String, String>>): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 20000
            conn.readTimeout = 60000
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(archive.size)
            conn.setRequestProperty("User-Agent", "kelevra")
            zagolovki.forEach { (name, value) -> conn.setRequestProperty(name, value) }
            conn.outputStream.use { it.write(archive) }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            code to body
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Чем кончилась одна попытка целиком. Нужна и работе (повторять или нет), и квитанции
     * пульта (принял ли сервер журнал).
     */
    internal enum class ИтогПопытки {
        /** Сервер ответил {"ok":true}: всё, что было, у него. */
        Отправлено,

        /** Новых строк нет: всё прежнее сервер уже принял раньше. */
        Нечего,

        /** Сервер отказал по содержимому; хвост ещё не безнадёжен — повторить. */
        Отвергнуто,

        /** Сервер отказал тот же хвост [STUCK_LIMIT] раз подряд — хвост выброшен, повторять незачем. */
        Выброшено,

        /** Пятисотый ответ: серверу сейчас плохо, хвост не судим — повторить. */
        Сбой,

        /** До сервера не доехали: нет сети, DNS, таймаут — повторить. */
        НетСвязи,
    }

    /** Повторять ли работу: false — не получилось, имеет смысл повторить. */
    internal fun razobrano(i: ИтогПопытки): Boolean =
        i == ИтогПопытки.Отправлено || i == ИтогПопытки.Нечего || i == ИтогПопытки.Выброшено

    /**
     * Слово квитанции пульта для `prishli_zhurnal`/`diagnostika` — тот же смысл, что у Desktop:
     * `ok` — журнал принят сервером (или новых строк нет, всё прежнее он уже принял);
     * `oshibka-set` — до сервера не доехали (или не уложились в срок команды);
     * `oshibka-otkaz` — сервер ответил, но не принял. При ошибке журнал всё равно уходит позже
     * обычной очередью — квитанция говорит только про эту попытку.
     */
    internal fun slovoKvitancii(i: ИтогПопытки?): String = when (i) {
        ИтогПопытки.Отправлено, ИтогПопытки.Нечего -> "ok"
        ИтогПопытки.НетСвязи, null -> "oshibka-set"
        ИтогПопытки.Отвергнуто, ИтогПопытки.Выброшено, ИтогПопытки.Сбой -> "oshibka-otkaz"
    }

    /** Сколько команда пульта ждёт приёма журнала — как у Desktop (3 мин на команду). */
    internal const val SROK_KOMANDY_MS = 3 * 60_000L

    private val fon = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    /**
     * Отправить журнал сейчас и дождаться ответа сервера — для квитанции пульта.
     *
     * Раньше команда отвечала `ok`, как только просьба вставала в очередь WorkManager: сервер
     * считал журнал пришедшим, а он мог не уехать вовсе. Теперь попытка идёт сразу, и `ok`
     * значит «сервер принял». Попытка живёт отдельно от ожидания: если не уложилась в
     * [srokMs], она доезжает сама (отметки сдвинутся по факту), а квитанция — `oshibka-set`.
     *
     * Подстраховка ставится ДО попытки, а не после неудачи: процесс могут заморозить или убить
     * посреди ожидания (туннель выключен, команда пришла из фоновой работы) — тогда отправку
     * доделает WorkManager. Ставится с KEEP (ждущая просьба, в том числе в бэкоффе, не
     * заменяется) и с отсрочкой на срок команды, чтобы не идти вместе с этой попыткой и не
     * считать один отказ сервера дважды в счётчик безнадёжности. Успела попытка — отложенная
     * работа найдёт «нечего». После неудачи ничего сверх этого не ставится: повтор — обычный.
     */
    internal suspend fun otpravitDlyaPulta(
        prichina: String,
        srokMs: Long = SROK_KOMANDY_MS,
        podstrahovka: () -> Unit = { otpravitSeychas(prichina, zaderzhkaMs = srokMs) },
        poprobovat: suspend () -> ИтогПопытки = { popytka() },
    ): String {
        podstrahovka()
        val zadacha = fon.async {
            runCatching { poprobovat() }
                .onFailure { KLog.w(TAG, "журнал $prichina: попытка упала", it) }
                .getOrDefault(ИтогПопытки.НетСвязи)
        }
        val itog = kotlinx.coroutines.withTimeoutOrNull(srokMs) { zadacha.await() }
        if (itog == null) KLog.w(TAG, "журнал $prichina: сервер не ответил за ${srokMs / 1000} с")
        val slovo = slovoKvitancii(itog)
        KLog.i(TAG, "журнал $prichina: ${itog ?: "не дождался"} → $slovo")
        return slovo
    }

    /**
     * Одна попытка целиком. Возвращает:
     *  - true  — отправлять было нечего, отправилось или хвост выброшен как безнадёжный;
     *  - false — не получилось, имеет смысл повторить.
     */
    internal suspend fun runOnce(): Boolean = razobrano(popytka())

    /**
     * Единственная дверь к посылке: часовая работа, повтор, просьба сервера, частая цепочка и
     * команда пульта приходят сюда, и одновременно идёт только одна попытка — пришедший во
     * время неё получает её итог, а не шлёт свою.
     *
     * Раньше здесь стоял замок: вторая попытка ждала первую и шла следом. Одну посылку дважды
     * это уже не слало (отметки сдвигались), но всё равно выходило по POST на каждого
     * пришедшего: после удачи вторая везла строки журнала о первой, после отказа или обрыва —
     * тот же хвост ещё раз, тут же, без паузы повтора. Сошедшиеся работы — обычное дело:
     * запуск приложения ставит и часовую, и «давно не отправляли».
     */
    internal suspend fun popytka(): ИтогПопытки = odnaPopytka.vypolnit(
        delo = { popytkaTselikom() },
        novoe = { svoya -> if (!svoya) KLog.i(TAG, "посылка уже идёт — жду её итог, свою не шлю") },
    )

    private val odnaPopytka = OdnaZaRaz<ИтогПопытки>(fon)

    private suspend fun popytkaTselikom(): ИтогПопытки {
        val marks = loadMarks()
        // Отчёты о падениях идут первыми: если посылка упрётся в потолок, обрежется
        // обычный журнал, а не разбор падения.
        val sbor = collectLogs(sourceDirs(ownLogsDir, downloadLogsDir), marks)
        val parts = collectReports(reportRoots, marks) + sbor.parts
        if (parts.isEmpty()) {
            KLog.i(TAG, "отправлять нечего: новых логов нет")
            return ИтогПопытки.Нечего
        }

        val (archive, taken) = buildArchive(parts)
        if (archive.isEmpty() || taken.isEmpty()) {
            KLog.i(TAG, "архив пустой, отправка отменена")
            return ИтогПопытки.Нечего
        }

        KLog.i(TAG, "отправляю логи: ${taken.size} шт., ${archive.size / 1024} КБ сжатыми")
        val popytka = runCatching { upload(archive, Kelevra.currentHost(), Kelevra.currentDeviceKey()) }
            .onFailure { KLog.w(TAG, "отправка логов сорвалась", Kelevra.maskThrowable(it)) }
        // Исключение из upload() = до сервера ВООБЩЕ не доехали (нет сети, DNS, таймаут):
        // о хвосте это не говорит ничего, судить его нельзя. Уходим как раньше, счётчик
        // безнадёжности не трогаем — иначе телефон без сети 7 часов (бэкофф 1ч+2ч+4ч при
        // неизменном хвосте) выбросил бы совершенно целые логи.
        if (popytka.isFailure) return ИтогПопытки.НетСвязи
        val ishod = popytka.getOrDefault(ИсходОтправки.ВременныйСбой)
        // Пятисотый ответ значит «серверу сейчас плохо», а не «архив негодный»: он
        // приходит при нехватке места под журналы и при сбое записи. Уходим как при
        // отсутствии сети, счётчик безнадёжности не трогаем.
        if (ishod == ИсходОтправки.ВременныйСбой) return ИтогПопытки.Сбой
        if (ishod == ИсходОтправки.Отвергнуто) {
            // Сюда доходит только РЕАЛЬНЫЙ ответ сервера с отказом. Протокол не говорит,
            // отказ временный или архив навсегда битый (см. STUCK_LIMIT) — единственный
            // признак безнадёжности: тот же самый хвост отвергается заново несколько раз
            // подряд, уже после бэкоффа.
            if (recordFailureAndCheckStuck(taken)) {
                KLog.w(
                    TAG,
                    "хвост из ${taken.size} шт. отвергнут ${Pult.int("zhurnal.stuck_limit", STUCK_LIMIT)} раз подряд без изменений — " +
                        "считаю его безнадёжным и выбрасываю из очереди",
                )
                zapomnit(marks, sbor.uchteno, taken)
                saveMarks(marks)
                clearStuckState()
                // true — не «отправлено», а «разобрано»: WorkManager не должен
                // долбить в этот же битый хвост ещё сутки, блокируя новые логи.
                return ИтогПопытки.Выброшено
            }
            return ИтогПопытки.Отвергнуто
        }
        clearStuckState()

        // Отметки двигаем только после успеха: сорванная отправка не должна съесть кусок.
        zapomnit(marks, sbor.uchteno, taken)
        saveMarks(marks)
        Settings.logUploadLastOk = System.currentTimeMillis()
        KLog.i(TAG, "логи отправлены")
        return ИтогПопытки.Отправлено
    }

    /** Сколько ждать подъёма туннеля перед посылкой, если служба должна работать. */
    internal const val ZHDAT_TUNNEL_MS = 20_000L

    /** Пауза после того, как туннель поднялся у нас на глазах: система переводит сеть. */
    internal const val POSLE_PODYOMA_MS = 3_000L

    /**
     * Не начинать посылку, пока поднимается своя служба.
     *
     * Зачем (разбор 24.10.2026, журналы nginx VPS1/VPS2 и телефона 14-1 23.10 13:01–13:02 и
     * 15:00): система подняла процесс ради часовой работы, работа начала POST /logs, а через
     * полсекунды стартовала служба и подняла VPN. Android сменил сеть: JobScheduler остановил
     * все работы с условием «есть сеть» («Job was cancelled»), сокет посылки — «Connection
     * reset». Сервер получал обрывок («архив логов недовезён», 408 при замёрзшем сокете),
     * журнал уезжал повтором через 7 минут. Так рвались 11 из 15 обрывов на VPS1 и 3 из 4
     * телефонных на VPS2 за 10–24.10.
     *
     * Ждём, только пока туннель действительно поднимается: служба должна работать ([nuzhen]),
     * её вход ещё не слушает ([podnyat]) и она не погасила туннель сама ([pogashen]).
     * Срок [srokMs] — только потолок на случай, когда служба так и не пришла (холодный процесс,
     * отозванное разрешение VPN): тогда шлём как есть. Возвращает, сколько ждали.
     *
     * «Погашен» спрашиваем у самой службы ([BoxService.tunnelPogashen]), а не у обстановки
     * автомата: дома служба держит туннель погашенным, и ждать его там — впустую стоять весь
     * срок; но «дома» по обстановке ещё не значит «туннеля не будет» — с выключенным автоматом
     * ядро поднимается и дома, и посылку под его подъём начинать как раз нельзя. Погасила
     * служба туннель по ходу ожидания (холодный процесс: решение «дома» приходит через
     * секунды) — выходим сразу.
     */
    internal suspend fun dozhdatsyaTunnelya(
        nuzhen: () -> Boolean = { runCatching { Settings.startedByUser }.getOrDefault(false) },
        podnyat: () -> Boolean = { ZapasnoyPut.tunnelPodnyat() },
        pogashen: () -> Boolean = { BoxService.zhiva && BoxService.tunnelPogashen },
        srokMs: Long = Pult.long("zhurnal.zhdat_tunnel_ms", ZHDAT_TUNNEL_MS),
        shagMs: Long = 500L,
        spat: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
    ): Long {
        if (srokMs <= 0 || !nuzhen()) return 0L
        if (pogashen()) return 0L
        if (podnyat()) return 0L
        var zhdali = 0L
        while (zhdali < srokMs) {
            spat(shagMs)
            zhdali += shagMs
            if (podnyat()) {
                spat(POSLE_PODYOMA_MS)
                zhdali += POSLE_PODYOMA_MS
                KLog.i(TAG, "посылка ждала подъёма туннеля ${zhdali / 1000} с")
                return zhdali
            }
            if (pogashen()) {
                KLog.i(TAG, "служба погасила туннель — ждать нечего, шлю (ждали ${zhdali / 1000} с)")
                return zhdali
            }
        }
        KLog.i(TAG, "туннель не поднялся за ${srokMs / 1000} с — шлю как есть")
        return zhdali
    }

    class UploadTask(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
        override suspend fun doWork(): Result {
            if (!io.nekohasekai.sfa.bg.Razblokirovka.da(applicationContext)) return Result.retry()
            io.nekohasekai.sfa.bg.pult.Pult.zagruzitEsliNado()
            // Звено частой цепочки ставит следующее, пока срок пульта не вышел.
            if (WORK_NAME_CHASTO in tags &&
                chastoSeychas(io.nekohasekai.sfa.bg.pult.Pult.vremya("zhurnal.chasto_do"), System.currentTimeMillis())
            ) {
                sleduyushchiyChasto(CHASTO_MINUT)
            }
            dozhdatsyaTunnelya()
            val ok = runCatching { runOnce() }
                .onFailure { KLog.w(TAG, "отправка логов упала", it) }
                .getOrDefault(false)
            if (ok) {
                Settings.logUploadRetrySince = 0L
                return Result.success()
            }
            // Повторяем, но не дольше суток: дальше ждём следующего вечера.
            val since = Settings.logUploadRetrySince.takeIf { it > 0 } ?: System.currentTimeMillis()
            Settings.logUploadRetrySince = since
            if (System.currentTimeMillis() - since >= Pult.long("zhurnal.retry_give_up_millis", RETRY_GIVE_UP_MILLIS)) {
                KLog.w(TAG, "сутки повторов не дали результата — ждём следующего вечера")
                Settings.logUploadRetrySince = 0L
                return Result.success()
            }
            // `Result.retry()` из ПЕРИОДИЧЕСКОЙ работы стоит дороже, чем кажется: откат
            // WorkManager заменяет собой период, а не идёт рядом с ним. Час, два, четыре —
            // и часовая отправка превращается в четырёхчасовую. 12.09.2026 из-за этого
            // журнал не уезжал с 15:10 до вечера, и разбирать жалобу было нечем ровно
            // тогда, когда она случилась. Поэтому period не трогаем (успех), а повтор
            // ставим отдельной одноразовой работой через несколько минут.
            povtorPozzhe()
            return Result.success()
        }
    }
}
