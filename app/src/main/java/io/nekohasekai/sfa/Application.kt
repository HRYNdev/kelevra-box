package io.nekohasekai.sfa

import android.app.Application
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.PowerManager
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.sfa.bg.AppChangeReceiver
import io.nekohasekai.sfa.bg.AppLog
import io.nekohasekai.sfa.bg.CrashReportManager
import io.nekohasekai.sfa.bg.KLog
import io.nekohasekai.sfa.bg.LogUploadWork
import io.nekohasekai.sfa.bg.OOMReportManager
import io.nekohasekai.sfa.bg.Razblokirovka
import io.nekohasekai.sfa.bg.RazovyyZapusk
import io.nekohasekai.sfa.bg.UpdateProfileWork
import io.nekohasekai.sfa.constant.Bugs
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.utils.AppLifecycleObserver
import io.nekohasekai.sfa.utils.HookModuleUpdateNotifier
import io.nekohasekai.sfa.utils.HookStatusClient
import io.nekohasekai.sfa.utils.PrivilegeSettingsClient
import io.nekohasekai.sfa.vendor.Vendor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import io.nekohasekai.sfa.Application as BoxApplication

class Application : Application() {
    override fun attachBaseContext(base: Context?) {
        super.attachBaseContext(base)
        application = this
    }

    override fun onCreate() {
        super.onCreate()
        // Сборщик крашей ставим ПЕРВЫМ делом, до всего, что умеет бросать.
        // Раньше он поднимался на 13 строк ниже походов в Room, и падения самого
        // старта — ровно те, что ловили в бою 15.08.2026, — своим сборщиком не
        // записывались вообще: приходилось выковыривать их из системного logcat.
        // Причина падений: TileService у нас directBootAware, а <application> — нет,
        // поэтому процесс иногда поднимается ДО разблокировки телефона, когда
        // шифрованное хранилище (CE) ещё недоступно.
        val baseDir = filesDir
        baseDir.mkdirs()
        val workingDir = getExternalFilesDir(null)
        val tempDir = cacheDir
        tempDir.mkdirs()
        if (workingDir != null) {
            workingDir.mkdirs()
            CrashReportManager.install(workingDir, baseDir)
            OOMReportManager.install(workingDir)
        }

        // Своя запись журнала — сразу за сборщиком крашей и до всего остального:
        // ровно старт процесса и интересен, когда разбираешь «оно само включилось».
        // Ни разрешений, ни Room это не трогает — можно и до разблокировки телефона.
        runCatching { AppLog.start(this) }
        // Падение процесса — стеком целиком в свой журнал напрямую: системная запись
        // AndroidRuntime идёт только в logcat, а его прошивки Huawei/Honor режут.
        // Ставится поверх сборщика крашей и зовёт его следом.
        KLog.ustanovitLovushku()
        // Исполнитель команд пульта — сразу: фоновая работа может принять пульт раньше,
        // чем фон ниже прочитает его с диска.
        io.nekohasekai.sfa.bg.pult.Pult.ispolnitel = io.nekohasekai.sfa.bg.pult.PultIspolnitel
        // До разблокировки пульт с диска не поднимается (см. Pult.zagruzit); убийство процесса
        // системой падением на испытании не считается (см. PrichinaSmerti).
        io.nekohasekai.sfa.bg.pult.Pult.razblokirovano = {
            (getSystemService(Context.USER_SERVICE) as android.os.UserManager).isUserUnlocked
        }
        io.nekohasekai.sfa.bg.pult.Pult.proshlyyUpal = { io.nekohasekai.sfa.bg.pult.PrichinaSmerti.proshlyyUpal(this) }

        AppLifecycleObserver.register(this)

//        Seq.setContext(this)
        runCatching {
            Libbox.setLocale(Locale.getDefault().toLanguageTag())
        }.onFailure {
            KLog.d("Application", "set locale: ${it.message}")
        }

        // Не трогает Room — только IPC до системного биндера, до CE-хранилища
        // не касается.
        HookStatusClient.register(this)

        // Всё, что читает Room (настройки) или шифрованное хранилище, — только после
        // разблокировки (первого PIN): процесс может подняться до неё (плитка directBootAware),
        // и тогда любое такое обращение — SQLiteCantOpenDatabaseException и падение процесса,
        // после которого служба не поднималась до ручного запуска (29.11.2026, OxygenOS 16).
        // Пока заперто — ждём ACTION_USER_UNLOCKED; BootReceiver (BOOT_COMPLETED приходит
        // уже после разблокировки) тоже дёргает [poprobovatPosleRazblokirovki].
        if (!Razblokirovka.da(this)) {
            KLog.i("Application", "телефон ещё не разблокирован — базу и хранилище не трогаю, отложенный запуск после разблокировки")
            val ozhidanie = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (poprobovatPosleRazblokirovki()) runCatching { unregisterReceiver(this) }
                }
            }
            ContextCompat.registerReceiver(
                this,
                ozhidanie,
                IntentFilter(Intent.ACTION_USER_UNLOCKED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            // Разблокировка могла случиться между проверкой и подпиской.
            if (poprobovatPosleRazblokirovki()) runCatching { unregisterReceiver(ozhidanie) }
        } else {
            poprobovatPosleRazblokirovki()
        }

        if (Vendor.isPerAppProxyAvailable()) {
            registerReceiver(
                AppChangeReceiver(),
                IntentFilter().apply {
                    addAction(Intent.ACTION_PACKAGE_ADDED)
                    addAction(Intent.ACTION_PACKAGE_REPLACED)
                    addDataScheme("package")
                },
            )
        }
    }

    private val posleRazblokirovki = RazovyyZapusk({ Razblokirovka.da(this) }) { zapustitPosleRazblokirovki() }

    /** true — разблокировано и отложенный запуск прошёл (или уже шёл); false — ещё заперто. */
    fun poprobovatPosleRazblokirovki(): Boolean = posleRazblokirovki.poprobovat()

    private fun zapustitPosleRazblokirovki() {
        // Каталоги берём заново: до разблокировки внешнего каталога нет (getExternalFilesDir == null),
        // и прежний захват на старте процесса оставлял libbox без настройки до конца жизни процесса.
        val baseDir = filesDir
        baseDir.mkdirs()
        val workingDir = getExternalFilesDir(null)
        val tempDir = cacheDir
        tempDir.mkdirs()
        if (workingDir != null) {
            workingDir.mkdirs()
            CrashReportManager.install(workingDir, baseDir)
            OOMReportManager.install(workingDir)
        }
        // Своя запись журнала и сборщики отчётов на старте, пока было заперто, не поднялись.
        runCatching { AppLog.start(this) }
        runCatching { CrashReportManager.ensureInstalled() }
        runCatching { OOMReportManager.ensureInstalled() }

        // фоновая проверка обновлений: планируем при каждом запуске, иначе она
        // включалась только когда человек сам лез в настройки (читает Settings — Room)
        runCatching { Vendor.scheduleAutoUpdate() }

        @Suppress("OPT_IN_USAGE")
        GlobalScope.launch(Dispatchers.IO) {
            // PrivilegeSettingsClient.register синхронно читает настройки, то есть Room.
            // В onCreate этого делать нельзя: плитка быстрых настроек объявлена
            // directBootAware, поэтому процесс поднимается ещё ДО первой разблокировки
            // телефона, когда шифрованное хранилище пользователя недоступно и Room
            // отвечает исключением — приложение не стартовало вовсе (15.08.2026,
            // дважды подряд). Здесь же поход отложен и не роняет старт.
            runCatching { PrivilegeSettingsClient.register(this@Application) }
            initialize(baseDir, workingDir, tempDir)
            // Пульт с диска — до расписаний: период профиля и журнала читаются из него.
            // filesDir — шифрованное хранилище, поэтому здесь, а не в onCreate.
            runCatching { io.nekohasekai.sfa.bg.pult.Pult.zagruzit(baseDir) }.onFailure { KLog.w("KelevraPult", "пульт с диска не поднялся: ${it.message}") }
            // Последняя сводка /info — для старта без сети (карточка, панель, ответ на жалобу).
            runCatching { io.nekohasekai.sfa.compose.screen.home.SubscriptionRefresh.podnyatSDiska() }
            UpdateProfileWork.reconfigureUpdater()
            // Суточная отправка логов: ставится здесь же, в фоне и после Room —
            // тумблер лежит в настройках, а их до разблокировки читать нельзя.
            LogUploadWork.schedule()
            HookModuleUpdateNotifier.sync(this@Application)
        }

        // Служба, которую человек включил, пропадает без следа, когда система убивает
        // процесс: сама она не возвращается. Каждый подъём процесса (фоновая работа,
        // плитка, экран) — повод проверить и поднять, а не вышло — сказать человеку.
        runCatching { io.nekohasekai.sfa.bg.AvtoVozvrat.proveritPosleStartaProcessa(this) }
    }

    private fun initialize(baseDir: File, workingDir: File?, tempDir: File) {
        val actualWorkingDir = workingDir ?: return
        setupLibbox(baseDir, actualWorkingDir, tempDir)
    }

    fun reloadSetupOptions() {
        val baseDir = filesDir
        val workingDir = getExternalFilesDir(null) ?: return
        val tempDir = cacheDir
        Libbox.reloadSetupOptions(createSetupOptions(baseDir, workingDir, tempDir))
    }

    private fun setupLibbox(baseDir: File, workingDir: File, tempDir: File) {
        Libbox.setup(createSetupOptions(baseDir, workingDir, tempDir))
    }

    private fun createSetupOptions(baseDir: File, workingDir: File, tempDir: File): SetupOptions = SetupOptions().also {
        it.basePath = baseDir.path
        it.workingPath = workingDir.path
        it.tempPath = tempDir.path
        it.fixAndroidStack = Bugs.fixAndroidStack
        it.logMaxLines = 3000
        it.debug = BuildConfig.DEBUG
        it.crashReportSource = "Application"
        it.oomKillerEnabled = Settings.oomKillerEnabled
        it.oomKillerDisabled = Settings.oomKillerDisabled
        it.oomMemoryLimit = Settings.oomMemoryLimitMB.toLong() * 1024L * 1024L
    }

    companion object {
        lateinit var application: BoxApplication
        val notification by lazy { application.getSystemService<NotificationManager>()!! }
        val connectivity by lazy { application.getSystemService<ConnectivityManager>()!! }
        val packageManager by lazy { application.packageManager }
        val powerManager by lazy { application.getSystemService<PowerManager>()!! }
        val notificationManager by lazy { application.getSystemService<NotificationManager>()!! }
        val wifiManager by lazy { application.getSystemService<WifiManager>()!! }
        val clipboard by lazy { application.getSystemService<ClipboardManager>()!! }
    }
}
