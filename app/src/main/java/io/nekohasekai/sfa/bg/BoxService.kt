package io.nekohasekai.sfa.bg

import io.nekohasekai.sfa.bg.pult.Pult

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.MutableLiveData
import go.Seq
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.bg.path.HonestProbe
import io.nekohasekai.sfa.bg.path.PathRegistry
import io.nekohasekai.sfa.bg.path.ProbeSocket
import io.nekohasekai.sfa.bg.path.RoomNote
import io.nekohasekai.sfa.compose.MainActivity
import io.nekohasekai.sfa.compose.screen.home.SubscriptionRefresh
import io.nekohasekai.sfa.constant.Action
import io.nekohasekai.sfa.constant.Alert
import io.nekohasekai.sfa.constant.Status
import io.nekohasekai.sfa.database.ProfileManager
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.ktx.hasPermission
import io.nekohasekai.sfa.vendor.Vendor
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.net.DatagramSocket
import java.net.Socket
import kotlin.concurrent.thread

class BoxService(private val service: Service, private val platformInterface: PlatformInterface) : CommandServerHandler {
    companion object {
        private const val PROFILE_UPDATE_INTERVAL = 15L * 60 * 1000 // 15 minutes in milliseconds
        private const val TAG = "BoxService"

        /** Реже этого за новым токеном комнаты не ходим: под белым списком сервер недоступен. */
        private const val TOKEN_REFRESH_PAUSE_MILLIS = 10L * 60 * 1000

        /**
         * По этим словам собственный лог ядра повторяется предупреждением: паника,
         * ошибка, отказ. Список короткий нарочно — иначе повтором станет весь поток.
         */
        private val LOUD_CORE_WORDS = listOf("panic", "FATAL", "ERROR", "goroutine stack")

        /** Сколько живёт отметка «перечитать попросил человек» ([TunnelFacts.reloadByHuman]). */
        private const val RELOAD_BY_HUMAN_WINDOW_MILLIS = 10_000L

        /** Когда экран поставил отметку «перечитать попросил человек» (elapsedRealtime), 0 — нет. */
        @Volatile
        private var reloadByHumanAt = 0L

        /**
         * Отметка перед `serviceReload`, который попросил сам человек: такое перечитывание
         * идёт сразу и при живой комнате ([TunnelFacts.reloadDeferred]). Командный сервер
         * libbox передаёт команду без аргументов, иначе сервису это не узнать.
         */
        fun markReloadByHuman() {
            reloadByHumanAt = SystemClock.elapsedRealtime()
        }

        /**
         * Служба в этом процессе запущена и не останавливалась. Новый процесс начинает с
         * false — так [AvtoVozvrat] видит, что человек службу включал, а её нет.
         */
        @Volatile
        var zhiva = false
            private set

        /**
         * Когда (elapsedRealtime) до службы последний раз дошла команда на запуск, 0 — ни
         * разу в этом процессе. По ней [AvtoVozvrat] проверяет, что `startForegroundService`
         * не ушёл в пустоту.
         */
        @Volatile
        var komandaPrishlaAt = 0L
            private set

        /**
         * Служба сама погасила туннель (дома) и не поднимает его прямо сейчас — для всего
         * процесса. Повторяет `tunnelSuspended`, но снимается уже в начале подъёма
         * (`resumeTunnel`), а не после него. Пока true, туннеля не будет, пока автомат не
         * решит иначе: так фоновые работы ([LogUploadWork.dozhdatsyaTunnelya]) понимают, что
         * ждать нечего. Читать вместе с [zhiva]: у остановленной службы значение не обнуляется.
         */
        @Volatile
        var tunnelPogashen = false
            private set

        fun start() {
            val intent =
                runBlocking {
                    withContext(Dispatchers.IO) {
                        Intent(Application.application, Settings.serviceClass())
                    }
                }
            ContextCompat.startForegroundService(Application.application, intent)
        }

        /** Кто попросил остановку — едет в записи перехода ([Zapisi.perehod]). */
        const val EXTRA_KTO = "kelevra.kto"

        /**
         * @param kto кто выключает: «человек: кнопка», «человек: плитка», «приложение: смена
         *   профиля»… Без этого в записях «человек нажал» и «приложение перезапустилось само»
         *   выглядели одинаково.
         */
        fun stop(kto: String = "не указан") {
            Application.application.sendBroadcast(
                Intent(Action.SERVICE_CLOSE).setPackage(
                    Application.application.packageName,
                ).putExtra(EXTRA_KTO, kto),
            )
        }
    }

    /**
     * Наш дескриптор tun. Пишет [VPNService.openTun] (поток libbox внутри
     * `startOrReloadService`, то есть под [tunnelLock] вызывающего) и закрытие под тем же
     * замком; читают гашение, остановка и факты туннеля. Volatile — чтобы чтение вне замка
     * ([TunnelFacts.suspendNeeded] через `fileDescriptor != null`) видело свежее значение.
     */
    @Volatile
    var fileDescriptor: ParcelFileDescriptor? = null

    /** Из чего собран живой tun ([TunSnimok]); `null` — tun нет или снимка не помним. */
    @Volatile
    internal var tunSnimok: TunSnimok? = null

    /**
     * Закрыть наш дескриптор tun и забыть снимок. Звать под [tunnelLock].
     *
     * @return true, если было что закрывать.
     */
    private fun zakrytTun(): Boolean {
        val pfd = fileDescriptor ?: return false
        fileDescriptor = null
        tunSnimok = null
        runCatching { pfd.close() }
        return true
    }

    /** tun остался без читателя (ядро не поднялось) — отпускаем, чтобы пакеты не уходили в никуда. */
    private fun otpustitTun(pochemu: String) {
        val fd = fileDescriptor?.let { runCatching { it.fd }.getOrNull() }
        if (zakrytTun()) KLog.w(TAG, "tun ($fd) отпущен: $pochemu — трафик пойдёт напрямую до следующего подъёма")
    }

    private val status = MutableLiveData(Status.Stopped)
    private val binder = ServiceBinder(status)
    private val notification = ServiceNotification(status, service)
    private lateinit var commandServer: CommandServer

    private var receiverRegistered = false

    /**
     * Сервис останавливается или остановлен. Ставится первой строкой остановки, снимается
     * командой на запуск. Пересборки ядра из потоков, переживших стоп (подъём комнаты,
     * автомат), смотрят сюда — см. [TunnelFacts.rebuildAllowed].
     */
    @Volatile
    private var serviceStopping = false

    /**
     * Выключить попросили, пока служба поднималась (`Starting`): остановке ещё не за что
     * взяться, и раньше просьба молча терялась — VPN оставался включённым. Кто просил;
     * выполняется в конце подъёма ([vypolnitOtlozhennyyStop]), `null` — не просили.
     */
    @Volatile
    private var otlozhennyyStop: String? = null

    /**
     * Включить попросили, пока служба гасится (`Stopping`): раньше команда терялась и
     * служба доезжала до «выключено». Выполняется после остановки.
     */
    @Volatile
    private var otlozhennyyStart = false

    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Action.SERVICE_CLOSE -> {
                        val kto = intent.getStringExtra(EXTRA_KTO) ?: "не указан"
                        if (!stopService(kto) && status.value == Status.Starting) {
                            KLog.i(TAG, "стоп во время подъёма (кто: $kto) — выполню, когда подъём дойдёт до конца")
                            otlozhennyyStop = kto
                        }
                    }

                    PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            serviceUpdateIdleMode()
                        }
                    }
                }
            }
        }

    private fun startCommandServer() {
        val commandServer = CommandServer(this, platformInterface)
        commandServer.start()
        this.commandServer = commandServer
    }

    private var lastProfileName = ""

    /**
     * Туннель погашен автоматом: ядро и tun сняты, а сам сервис жив.
     *
     * Живой сервис здесь — не мелочь, а условие всей затеи. Он держит подписку на смену
     * сети, поэтому уход из дома виден бесплатно, и он же держит выданное разрешение на
     * VPN, поэтому второй раз его не спрашивают.
     */
    @Volatile
    private var tunnelSuspended = false
        set(value) {
            field = value
            tunnelPogashen = value
        }

    private val tunnelLock = Any()

    /**
     * Нужна ли комната прямо сейчас.
     *
     * Раньше ядро olcRTC поднималось вместе с сервисом и держало видеозвонок круглосуточно.
     * Это и батарея, и — важнее — постоянная сессия в чужой комнате, тогда как вся защита
     * схемы держится ровно на обратном: звонок живёт столько, сколько нужен. Теперь решение
     * принимает автомат (или человек, выбравший комнату руками), а сервис только исполняет.
     */
    @Volatile
    private var roomWanted = false

    /**
     * Подъём комнаты идёт прямо сейчас, в потоке `olcrtc-raise`.
     *
     * Раньше подъём шёл в потоке того, кто попросил, — то есть в потоке автомата, и держал
     * его замер 08.08.2026 на 69 секунд. Всё это время автомат был слеп: круг не крутился,
     * экран и шторка стояли на том, что было до подъёма. Теперь просьба возвращается сразу
     * с [AutoMode.RoomAck.Raising], а этот флаг не даёт следующим заходам просить второй раз.
     */
    @Volatile
    private var roomRaising = false

    /**
     * Туннель поднимают ради комнаты — просьба о ней придёт следом.
     *
     * Держится от подъёма туннеля до первой просьбы про комнату или гашения туннеля. Нужна
     * одной вещи: ядро на подъёме собирается уже с приложением вне tun, как соберут его
     * после входа в комнату ([TunnelFacts.selfOutsideTun]).
     */
    @Volatile
    private var roomAhead = false

    /** Работающее ядро собрано с приложением вне tun. */
    @Volatile
    private var coreSelfOutsideTun = false

    /** Работающее ядро собрано под комнату: отказ QUIC, только IPv4, остальное в комнату. */
    @Volatile
    private var coreRoomConfig = false

    /** Работающее ядро собрано под выбранный руками выход WB Chat: отказ QUIC и IPv6 в его сокс. */
    @Volatile
    private var coreWbConfig = false

    /**
     * Перечитывание конфига отложено, пока жила комната: ядро исполняет прежний профиль.
     * Снимается любой удачной пересборкой — она читает файл заново.
     */
    @Volatile
    private var profileReloadPending = false

    /** Когда последний раз ходили к серверу за свежим токеном комнаты. */
    private var tokenRefreshedAt = 0L

    /** Что автомат умеет сделать с сервисом. Больше он ни во что не лезет. */
    private val autoModeHost = object : AutoMode.Host {
        override fun suspendTunnel(reason: String): Boolean = this@BoxService.suspendTunnel(reason)

        override fun resumeTunnel(reason: String, roomNext: Boolean): Boolean = this@BoxService.resumeTunnel(reason, roomNext)

        override fun tunnelLive(): Boolean = !tunnelSuspended

        override fun roomRaising(): Boolean = roomRaising || OlcRtcWatchdog.restarting

        // Отдаём тот конфиг, который ядро исполняет сейчас, а не файл профиля: правки
        // живут только в памяти, и по файлу автомат не увидел бы ни запрета QUIC, ни
        // входов, закреплённых за путями. Ядра ещё нет — остаётся файл, как раньше.
        override fun profileConfig(): String? = runningConfig ?: runCatching {
            val profile = runBlocking { ProfileManager.get(Settings.selectedProfile) } ?: return null
            File(profile.typed.path).readText()
        }.getOrNull()

        override fun selectExit(group: String, tag: String) {
            // Локальный клиент к своему же командному серверу: тот же путь, которым
            // выход переключает человек с главного экрана.
            Libbox.newStandaloneCommandClient().selectOutbound(group, tag)
            // Ядру эта команда неотличима от ручной, а кэш sing-box переживает перезапуск —
            // без пометки залипший выбор автомата держался бы навсегда (см. AutoModeSticky).
            AutoModeSticky.remember(group, tag)
        }

        override fun setRoomWanted(wanted: Boolean, reason: String): AutoMode.RoomAck =
            this@BoxService.setRoomWanted(wanted, reason)

        override fun prepareCoreForWb(reason: String): Boolean = this@BoxService.prepareCoreForWb(reason)

        override fun coreReadyForWb(): Boolean = coreWbConfig

        override fun perezapustitYadro(reason: String): Boolean? = this@BoxService.perezapustitYadro(reason)
    }

    /** Что ленивый «Дом» умеет сделать с сервисом ([VhodDomoyLenivyy]). */
    private val domHost = object : VhodDomoyLenivyy.Host {
        override fun gotovo(): Boolean = !serviceStopping && !tunnelSuspended && status.value == Status.Started && runningConfig != null

        override fun konfig(): String? = runningConfig

        override fun peresobrat(portal: String?): Long? = synchronized(tunnelLock) {
            if (serviceStopping || tunnelSuspended || status.value != Status.Started) return@synchronized null
            if (roomRaising || OlcRtcWatchdog.restarting || OlcRtcCore.state is OlcRtcCore.State.Starting || OlcRtcCore.isRunning()) return@synchronized null
            val t0 = SystemClock.elapsedRealtime()
            VhodDomoyLenivyy.zayavka(portal)
            try {
                restartCore("«Дом» ${if (portal == null) "снят" else "по живому пути: $portal"}")
                SystemClock.elapsedRealtime() - t0
            } catch (e: Exception) {
                KLog.w(TAG, "«Дом»: пересборка ядра не удалась: ${e.message}")
                -1L
            } finally {
                VhodDomoyLenivyy.konecZayavki()
            }
        }
    }

    /**
     * Самоподъём ([SamopodyomYadra]): сеть есть, канал мёртв — перезапустить ядро sing-box.
     *
     * Путь тот же, что у остальных пересборок ([restartCore]) и под тем же замком: tun при
     * том же снимке не пересоздаётся ([VPNService.openTun]), VPN-сеть Android не трогается —
     * окно без канала равно перезапуску самого ядра. Запрета трафика мимо туннеля, как у
     * Desktop, тут не нужно: tun всё это время открыт, пакеты в окне теряются, а не уходят
     * напрямую. Не поднялось — tun отпускается, как на любой неудачной пересборке.
     *
     * @return см. [AutoMode.Host.perezapustitYadro].
     */
    private fun perezapustitYadro(reason: String): Boolean? {
        synchronized(tunnelLock) {
            if (serviceStopping || tunnelSuspended || status.value != Status.Started) return null
            // Комнату поднимают или перезапускают — её вход идёт через это же ядро, ждём итога.
            if (roomRaising || OlcRtcWatchdog.restarting || OlcRtcCore.state is OlcRtcCore.State.Starting) return null
            KLog.w(TAG, "самоподъём: $reason — перезапускаю ядро")
            runCatching { Zapisi.perehod("samopodyom_yadra", reason, kto = "автомат") }
            return try {
                restartCore("самоподъём: $reason")
                true
            } catch (e: Exception) {
                KLog.w(TAG, "самоподъём: ядро не поднялось: ${e.message}")
                runCatching { Zapisi.perehod("samopodyom_yadra_neudacha", "$reason: ${e.message}", kto = "автомат") }
                false
            }
        }
    }

    private suspend fun startService() {
        try {
            // Старт сервиса не писался вообще: в журнале не было ни «стартую», ни имени
            // профиля, ни того, чем старт кончился. Разобрать «перезапустилось само»
            // без этой строки нельзя — не с чем сверять время.
            KLog.i(TAG, "сервис стартует")
            withContext(Dispatchers.Main) {
                notification.show(lastProfileName, R.string.status_starting)
            }

            val selectedProfileId = Settings.selectedProfile
            if (selectedProfileId == -1L) {
                stopAndAlert(Alert.EmptyConfiguration)
                return
            }

            val profile = ProfileManager.get(selectedProfileId)
            if (profile == null) {
                stopAndAlert(Alert.EmptyConfiguration)
                return
            }

            val content = File(profile.typed.path).readText()
            if (content.isBlank()) {
                stopAndAlert(Alert.EmptyConfiguration)
                return
            }

            lastProfileName = profile.name
            withContext(Dispatchers.Main) {
                notification.show(lastProfileName, R.string.status_starting)
            }

            DefaultNetworkMonitor.start()
            VhodDomoyLenivyy.host = domHost
            // Автомат слушает ту же смену сети, что и sing-box. Отдельного колбэка не
            // заводим: он стоит денег, а этот уже зарегистрирован.
            DefaultNetworkListener.start(AutoMode) { AutoMode.onNetworkChanged(it) }

            // Дома обход делает роутер, и своя обёртка поверх него только грузит телефон.
            // Смотрим ДО старта ядра: поднять туннель и через секунду погасить — хуже,
            // чем не поднимать вовсе.
            if (AutoMode.homeRightNow()) {
                KLog.i(TAG, "сервис запущен дома: профиль «$lastProfileName», ядро не поднимаем")
                tunnelSuspended = true
                status.postValue(Status.Started)
                Pult.sluzhbaPoshla()
                withContext(Dispatchers.Main) {
                    notification.show(lastProfileName, R.string.status_home)
                }
                AutoMode.start(autoModeHost, AutoMode.Situation.Home)
                io.nekohasekai.sfa.bg.pult.PultSvyaz.start()
                startSvoiTaymer()
                // Ядра тут нет, тиков статуса не будет — но обстановка меняться будет,
                // и шторка обязана идти за ней. Запускаем ПОСЛЕ AutoMode.start: первое же
                // значение придёт уже настоящим, без мигания текста. Тики подключит
                // resumeTunnel, когда автомат поднимет туннель.
                notification.start(coreLive = false)
                // Лучшего момента наполнить кэш наборов правил не будет: дома интернет
                // открыт и наш домен достижим напрямую, а нужен кэш ровно там, где его
                // уже не наполнить — в урезанной сети. Ядра здесь нет, поэтому список
                // наборов читаем прямо из профиля.
                fillRuleSetsAtHome(content)
                // Дома туннеля нет — присмотр WB Chat ждёт его подъёма и сам поднимет ядро.
                startWbChat()
                vypolnitOtlozhennyyStop()
                return
            }

            // Комната на старте НЕ поднимается — она нужна не всегда, а держать чужой
            // видеозвонок круглосуточно и есть то, чего схема избегает. Единственное
            // исключение: человек уже выбрал комнату руками, и этот выбор пережил
            // перезапуск сервиса — тогда поднимаем сразу, ДО sing-box, потому что для
            // sing-box это обычный socks-outbound на 127.0.0.1.
            roomWanted = !Settings.autoModeEnabled && Settings.autoModeManualRoom
            if (roomWanted) {
                // Поднимаем ПАРАЛЛЕЛЬНО старту ядра, а не до него. Подъём комнаты стоит
                // до полутора минут (вход в чужой видеозвонок), и пока он шёл, человек
                // смотрел на «Подключаюсь» и считал, что приложение стало медленнее.
                // Для sing-box комната — обычный socks-выход на петле: пока её нет, он
                // просто не может через неё ходить, а круг честно пишет «Поднимаю комнату».
                KLog.i(TAG, "комната выбрана человеком — поднимаю её параллельно старту ядра")
                thread(name = "olcrtc-warmup", isDaemon = true) { startOlcRtcIfEnabled() }
            }

            try {
                // Под тем же замком, что гашение и подъём туннеля: все пересборки ядра идут
                // через один замок, и первый подъём — не исключение (присмотр WB и комнаты
                // живут дольше одного старта службы и могут прийти с пересборкой параллельно).
                synchronized(tunnelLock) { startCore(content, "старт сервиса") }
            } catch (e: Exception) {
                stopAndAlert(Alert.CreateService, e.message)
                return
            }
            profileReloadPending = false
            // Ядро уже поднялось с залипшим кэшем sing-box. Если залипший выбор — это
            // выбор автомата, а не человека, возвращаем селектор на default из свежего
            // конфига; дальше автомат заново решает по живой обстановке.
            if (!Pult.vykl("vozvrat_zalipshego")) {
                AutoModeSticky.release(runningConfig) { g, t -> Libbox.newStandaloneCommandClient().selectOutbound(g, t) }
            }
            checkPathsHonestly("старт сервиса")

            if (commandServer.needWIFIState()) {
                val wifiPermission =
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                        android.Manifest.permission.ACCESS_FINE_LOCATION
                    } else {
                        android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
                    }
                if (!service.hasPermission(wifiPermission)) {
                    stopAndAlert(Alert.RequestLocationPermission)
                    return
                }
            }

            // Журнал ядра пишем только когда ядро есть: дома оно не поднимается вовсе.
            runCatching { CoreLog.start() }
            // Записи с полями живут рядом с журналом ядра и тем же сроком: без
            // поднятого ядра писать в них нечего (см. Zapisi).
            runCatching { Zapisi.start() }
            KLog.i(TAG, "сервис запущен: профиль «$lastProfileName», ядро поднято")
            status.postValue(Status.Started)
            Pult.sluzhbaPoshla()
            withContext(Dispatchers.Main) {
                notification.show(lastProfileName, R.string.status_started)
            }
            notification.start(coreLive = true)
            AutoMode.start(autoModeHost)
            // Связь с сервером, пока служба жива: опрос /info, испытание пульта, долгий опрос.
            io.nekohasekai.sfa.bg.pult.PultSvyaz.start()
            startSvoiTaymer()
            // После подъёма tun, не до: ядро WB Chat ходит через tun (см. WbChatConfigPatch),
            // и появившийся позже tun сменил бы ему исходящий порт посреди звонка.
            startWbChat()
        } catch (e: Exception) {
            stopAndAlert(Alert.StartService, e.message)
            return
        }
        vypolnitOtlozhennyyStop()
    }

    /**
     * Подъём дошёл до «запущена» — выполнить стоп, присланный во время подъёма
     * ([otlozhennyyStop]). Статус к этому моменту уже `Started`: его `postValue` ушёл на
     * главный поток раньше, чем `withContext(Main)` после него.
     */
    private suspend fun vypolnitOtlozhennyyStop() {
        val kto = otlozhennyyStop ?: return
        otlozhennyyStop = null
        KLog.i(TAG, "подъём дошёл до конца — выполняю стоп, присланный во время подъёма")
        withContext(Dispatchers.Main) { stopService(kto) }
    }

    /**
     * Раскладка per-app для tun.
     *
     * Апстрим намеренно заворачивает собственный пакет в свой же tun и спасается
     * только через `protect(fd)` на исходящих sing-box. Ядру olcRTC этого мало:
     * проверено 05.08 на эмуляторе — при поднятом tun медиапоток VP8 умирает через
     * ~20 с (`readVP8Track ... err=EOF`, дальше `OpenStream failed: timeout` и смерть
     * по liveness), хотя protect(fd) отработал на каждом сокете. Причина в том, что
     * ICE-кандидаты привязаны к `0.0.0.0` и адресу физического интерфейса, и защита
     * отдельного сокета не спасает от пересчёта маршрута при появлении tun.
     *
     * Поэтому при включённом olcRTC приложение целиком выводится из туннеля.
     * Для sing-box это безопасно: его исходящие и так идут через protected-сокеты
     * (`autoDetectInterfaceControl`), а не через таблицу маршрутов tun.
     */
    /**
     * Старт или пересборка ядра — единственная дверь для всех трёх путей.
     *
     * Битый набор в своём кэше не должен запирать ядро: 13.10.2026 на одном из телефонов файл набора
     * испортился при жёсткой перезагрузке, и ядро падало на нём при каждом старте, пока
     * набор не протух — сутки. Ядро называет такой набор номером ([RuleSetCache.brokenCachedTag]);
     * выкидываем файл и стартуем снова — набор уйдёт удалённым, ядро дотянет его само.
     * Больше одного захода на набор не бывает: выкинутого файла в кэше уже нет.
     */
    private fun startCore(content: String, reason: String) {
        var dropped = 0
        while (true) {
            val config = effectiveConfig(content)
            try {
                commandServer.startOrReloadService(
                    config,
                    OverrideOptions().apply {
                        autoRedirect = Settings.autoRedirect
                        applyPerAppProxy(content)
                    },
                )
                // Конфиг объявляем работающим только после удачного старта: при неудаче ядро
                // его не исполняет, и автомат не должен читать из него входы проб.
                runningConfig = config
                VhodDomoyLenivyy.yadroSobrano(reason)
                // Автомату — ровно здесь, в единственной двери всех пересборок. Входы пробы
                // ([ProbeInboundPatch]) при каждой сборке получают новые свободные порты; кто
                // пересобрал ядро и не сказал автомату, оставлял ему порты прошлой жизни ядра.
                // 20.10.2026: перечитывание профиля ([serviceReload0]) не говорило — честная
                // проба сутки стучала в старый порт («мёртв — локальный вход не отвечает»,
                // 261 раз у одного телефона). Раньше уведомляли отдельные пути (подъём из
                // погашенного, подъём комнаты, возврат после её неудачи), каждый сам; теперь
                // ни один путь не может это забыть. До AutoMode.start() вызов пустой.
                AutoMode.onCoreRebuilt("ядро собрано: $reason")
                return
            } catch (e: Exception) {
                val tag = RuleSetCache.brokenCachedTag(config, e.message)
                if (tag == null || dropped >= RuleSetLocalPatch.MAX_SETS || !RuleSetCache.drop(tag)) {
                    // libbox уже закрыл прежний экземпляр (он гасит старый до подъёма нового), а
                    // новый не встал: читателя у tun нет, пакеты приложений уходили бы в него и
                    // терялись. Отпускаем — трафик идёт напрямую, как и раньше при неудачной
                    // пересборке; следующий подъём заведёт tun заново.
                    otpustitTun("ядро не поднялось: ${e.message}")
                    throw e
                }
                dropped++
                KLog.w(TAG, "ядро споткнулось о набор «$tag» из кэша — выкинул его, стартую заново")
            }
        }
    }

    private fun OverrideOptions.applyPerAppProxy(content: String) {
        val self = Application.application.packageName

        // Ядро olcRTC не переживает собственный tun — выводим весь пакет наружу.
        //
        // Смотрим на саму комнату, а не на тумблер: тумблер стал аварийным выключателем
        // и по умолчанию разрешает комнату, а вывод приложения из туннеля нужен тогда,
        // когда комната живёт, поднимается или вот-вот понадобится. Раньше — только первые
        // два случая, и ядро, поднятое ради комнаты, собиралось без вывода: пересборка
        // после входа меняла список, и VPN-сеть пересоздавалась под вошедшим ядром
        // ([TunnelFacts.selfOutsideTun]). Снимается вывод пересборкой, когда комната больше
        // не нужна (см. [setRoomWanted]).
        val selfOutsideTun = selfOutsideTunNow()
        coreSelfOutsideTun = selfOutsideTun

        if (!Vendor.isPerAppProxyAvailable()) {
            // Устройство не умеет разделять трафик по приложениям — остаётся только
            // вывести из tun себя, и то если этого требует комната.
            if (selfOutsideTun) {
                excludePackage = PlatformInterfaceWrapper.StringArray(listOf(self).iterator())
                KLog.i(TAG, "olcRTC: $self выведен из tun (разделение по приложениям недоступно)")
            }
            return
        }

        val vybor = Settings.getEffectivePerAppProxyList()

        // Белый список — редкий ручной режим из расширенных настроек, и живёт он только
        // при включённом тумблере: смешивать его с чёрным нельзя, это обратные смыслы.
        if (Settings.perAppProxyEnabled &&
            Settings.getEffectivePerAppProxyMode() == Settings.PER_APP_PROXY_INCLUDE
        ) {
            includePackage =
                PlatformInterfaceWrapper.StringArray(
                    (if (selfOutsideTun) vybor - self else vybor + self).iterator(),
                )
            if (selfOutsideTun) KLog.i(TAG, "olcRTC: $self выведен из tun")
            return
        }

        // Чёрный список собирается из двух источников и НЕ ждёт тумблера.
        //
        // Тумблер живёт в расширенных настройках и по умолчанию выключен, а экран
        // «Приложения мимо сети» его не трогал: человек отмечал приложения, список
        // ложился в настройки и там же оставался — до ядра не доезжало ничего.
        // Снаружи это выглядело как сломанная настройка, ею и было.
        //
        // Базовый список приходит с сервера прямо в конфиге (`exclude_package` у tun) —
        // читаем его оттуда, а не из настроек: конфиг есть всегда, а сводка /info могла
        // ещё не приехать, и тогда исключение Госуслуг потерялось бы молча.
        val bazovye = PaketyMimoSeti.izKonfiga(content)
        var itog = bazovye + vybor
        itog = if (selfOutsideTun) itog + self else itog - self
        if (itog.isEmpty()) return

        excludePackage = PlatformInterfaceWrapper.StringArray(itog.iterator())
        KLog.i(TAG, "мимо сети: ${itog.size} приложений (с сервера ${bazovye.size}, выбрано ${vybor.size})")
        if (selfOutsideTun) KLog.i(TAG, "olcRTC: $self выведен из tun")
    }


    /**
     * Отдаёт пробам защиту от нашего же tun.
     *
     * Пробы ходят по физической сети, но привязки к ней мало: правило per-uid для VPN
     * стоит выше неё, и при поднятом туннеле «прямая» проба уходила в наш собственный
     * tun — то есть подтверждала дом сама себе. `protect(fd)` есть только у `VpnService`,
     * поэтому крючок ставит сервис, а [ProbeSocket] его только зовёт.
     *
     * Общий обход (`allowBypass`) для этого не годится: он открыл бы дорогу мимо туннеля
     * всем приложениям сразу. Постоянный вывод себя из tun — тоже: тогда мимо туннеля
     * пойдёт весь наш трафик, а не одна проба.
     */
    private fun installProbeProtector() {
        val vpn = service as? VpnService ?: return
        ProbeSocket.useProtector(
            object : ProbeSocket.Protector {
                override fun protect(socket: Socket): Boolean = note(vpn.protect(socket))

                override fun protect(socket: DatagramSocket): Boolean = note(vpn.protect(socket))

                /** Незащищённая проба меряет наш же туннель — это должно быть видно в логе. */
                private fun note(ok: Boolean): Boolean {
                    if (!ok) KLog.w(TAG, "проба: сокет защитить не вышло, замер пойдёт через наш же tun")
                    return ok
                }
            },
        )
    }

    /**
     * Поднимает ядро olcRTC, если его включили в настройках.
     *
     * Защита от петли. Ядро само ходит наружу по WebRTC, и если его сокеты попадут
     * в наш же tun, трафик туннеля пойдёт через туннель. Держится это так:
     *  1. `protect(fd)` на каждый сокет ядра — тот же вызов, что VPNService отдаёт
     *     sing-box в autoDetectInterfaceControl. Сокет намертво привязывается к
     *     физической сети, и поднятый позже tun его уже не забирает.
     *  2. Порядок: ядро стартует до openTun, то есть первые сокеты создаются, когда
     *     tun ещё не существует.
     *  3. Само ядро выкидывает интерфейсы tun/ppp/pptp из сбора ICE-кандидатов
     *     (internal/protect/pionnet.go), так что и кандидатов на нашем tun не будет.
     *  4. В режиме VPN без protect стартовать запрещено — [OlcRtcCore] откажет сам.
     *     В режиме без tun (ProxyService) петли нет, protect не нужен.
     *
     * Ошибка olcRTC не роняет сервис: этот выход просто не поднимается.
     */
    private fun startOlcRtcIfEnabled() {
        // Ни параметров комнаты, ни разрешения — стартовать нечем и незачем.
        if (!OlcRtcParams.roomAllowed) return

        val vpn = service as? VpnService
        if (vpn != null && VpnService.prepare(service) != null) {
            KLog.w(TAG, "olcRTC: разрешение на VPN не выдано, protect(fd) работать не будет")
        }
        val protector: ((Int) -> Boolean)? = vpn?.let { { fd: Int -> it.protect(fd) } }

        // Параметры комнаты приезжают с сервера, ручные значения их перебивают.
        val params = OlcRtcParams.resolve()

        val result =
            runCatching {
                OlcRtcCore.start(
                    params, protector, requireProtector = vpn != null,
                    stillNeeded = {
                        TunnelFacts.roomRaiseStillWanted(
                            serviceStopping = serviceStopping,
                            tunnelSuspended = tunnelSuspended,
                            roomAhead = roomAhead,
                            raising = roomRaising,
                            roomWanted = roomWanted,
                        )
                    },
                )
            }.getOrElse { OlcRtcCore.State.Failed(it.message ?: it.javaClass.simpleName) }

        when (result) {
            is OlcRtcCore.State.Ready -> {
                KLog.i(TAG, "olcRTC: выход поднят на 127.0.0.1:${params.socksPort}")
                // Сразу спрашиваем канал: «поднят» без прошедших байтов — это ещё не выход.
                OlcRtcCore.probe(params.socksPort)
                // Комната умирает молча — дальше за каналом следит присмотр и поднимает
                // ядро сам, если байты перестали ходить. После неудачного подъёма он
                // пробует снова, но только пока комната нужна: туннель не погашен, сервис
                // не останавливают и автомат стоит на комнате или ищет путь.
                if (Pult.vykl("storozh_komnaty")) KLog.i(TAG, "присмотр за комнатой выключен пультом")
                else OlcRtcWatchdog.start(
                    protector,
                    requireProtector = vpn != null,
                    // Присмотр поднимает комнату сам только пока ядро собрано под неё: на «ищем путь» приложение
                    // остаётся в tun ([AutoMode.roomSoughtForTun]), а Телемост — отдельный процесс без
                    // protect(fd), в tun он зациклился бы. Повтор в этом случае — дело автомата.
                    roomNeeded = {
                        !tunnelSuspended && !serviceStopping && AutoMode.roomNeeded() &&
                            (roomWanted || roomAhead || AutoMode.roomSoughtForTun())
                    },
                    raisingElsewhere = { roomRaising },
                )
            }

            else ->
                // Честно говорим и идём дальше без этого выхода.
                KLog.w(TAG, "olcRTC: выход не поднят (${OlcRtcCore.lastError}), продолжаем без него")
        }
    }

    /**
     * Конфиг, с которым реально стартует sing-box.
     *
     * Три правки, все только в памяти — файл профиля приходит с сервера и не наш:
     *  1. Наборы правил берутся из своего кэша ([RuleSetLocalPatch]). Идёт первой: без неё
     *     ядро на старте лезет за 22 наборами на наш домен, и в сети с белым списком старт
     *     не проходит вовсе — а значит не проходит и всё остальное.
     *  2. Комната поднялась — в маршруты идёт отказ по UDP/443 ([OlcRtcConfigPatch]).
     *     Выключена или не поднялась — не трогаем: резать QUIC ради мёртвого выхода
     *     незачем, от этого только хуже.
     *  3. На каждый путь — свой локальный вход и правило, которое привязывает вход к
     *     выходу ([ProbeInboundPatch]). Без этого спросить «жив ли путь» можно было
     *     только через общий вход, то есть через тот выход, который выбран прямо сейчас,
     *     и ради замера приходилось переставлять селектор живым людям под руку.
     *
     * Не легла третья правка — путь просто останется без входа, и проба скажет
     * «не проверено». Врать «работает» она в этом случае не имеет права.
     */
    private fun effectiveConfig(content: String): String {
        // Признак ML-KEM, которого ядро этой сборки не знает, — прочь до всех правок ([MlkemPriznak]).
        var result = MlkemPriznak.dlyaYadra(content)

        // Правки под комнату кладём, пока она нужна, а не только пока уже поднята: ядро
        // обязано быть собрано под комнату ДО входа в неё (см. [TunnelFacts.coreConfigStale]).
        // Решение запоминаем — по нему видно, надо ли пересобирать ядро перед входом и
        // когда комната стала не нужна.
        val roomInConfig = roomInConfig()
        coreRoomConfig = roomInConfig

        // Выключатели пульта (`vykl.*`): заплатка, которая оказалась виновата, гасится с
        // сервера без выпуска. Без пульта не выключено ничего.
        if (!Pult.vykl("nabory_iz_kesha")) {
            val rules = RuleSetLocalPatch.useCached(result, RuleSetCache.cached(), RuleSetCache::zaglushka)
            RuleSetLocalPatch.log(rules)
            RuleSetCache.report(rules)
            // Список нужен докачке: после правки удалённых наборов в конфиге уже нет,
            // и спросить «что вообще положено иметь» будет не у кого.
            ruleSetRemotes = rules.remotes
            result = rules.content
        } else {
            KLog.i(TAG, "наборы правил из кэша выключены пультом — ядро тянет их само")
            ruleSetRemotes = emptyList()
        }

        // Страховка идёт сразу после наборов и до всего остального: если правила не
        // доехали, дальше править было бы уже нечего — трафик ушёл бы в `final: direct`.
        val lifeline = LifelinePatch.addLifeline(result)
        LifelinePatch.log(lifeline)
        result = lifeline.content

        // Имена своих узлов ядро разрешает hosts-сервером профиля, а не DNS сети
        // ([UzlyBezDnsPatch]): после смены сети и под DPI на DNS набор узла не ждёт резолвер.
        if (!Pult.vykl("uzly_bez_dns")) {
            val uzly = UzlyBezDnsPatch.apply(result)
            UzlyBezDnsPatch.log(uzly)
            result = uzly.content
        }

        // Выбор выхода из прошлого запуска не должен перекрывать `default` с сервера:
        // 15.08.2026 залипшая в кэше «Комната» пережила починку канала и вставала обратно
        // при каждом старте ([CacheSelectPatch]).
        if (!Pult.vykl("kesh_vybora")) {
            val cacheSelect = CacheSelectPatch.dontStoreSelected(result)
            CacheSelectPatch.log(cacheSelect)
            result = cacheSelect.content
        }

        // Стек туннеля правим всегда, а не только под комнатой: порты трансляции
        // кончаются на любом выходе, в комнате это было просто заметнее.
        // С какой версии ключ не нужен — решает сама OlcRtcConfigPatch.tunnelStack по
        // версии ядра, чтобы апгрейд ядра не требовал правки этого места руками.
        val stack = OlcRtcConfigPatch.tunnelStack(result, Libbox.version())
        OlcRtcConfigPatch.log(stack)
        result = stack.content

        if (roomInConfig) {
            val v4 = OlcRtcConfigPatch.onlyIpv4(result)
            OlcRtcConfigPatch.log(v4)
            result = v4.content
        }


        if (roomInConfig) {
            val quic = OlcRtcConfigPatch.addQuicReject(result, OlcRtcParams.socksPort)
            OlcRtcConfigPatch.log(quic)
            result = quic.content
        }

        // Под белым списком разрешённое оператором — напрямую, остальное — в комнату.
        // И решение, и сам список без сети: вердикт уже известен, домены вшиты в APK,
        // а ядро пересобирается и на пути нажатой кнопки.
        if (roomInConfig &&
            OlcRtcConfigPatch.wantsFinalViaRoom(
                autoMode = Settings.autoModeEnabled,
                manualRoom = Settings.autoModeManualRoom,
                whitelistAgeMillis = NetworkModeDetector.whitelistAgeMillis(),
                ttlMillis = Pult.long("avtomat.hint_ttl_millis", AutoMode.HINT_TTL_MILLIS),
            )
        ) {
            // «Российское» сверх снимка — из профиля (набор своих правил «при белом списке»),
            // без него — вшитое. Выключатель пульта возвращает вшитое без выпуска.
            val dobavki = if (Pult.vykl("belye_iz_profilya")) {
                OlcRtcConfigPatch.DOBAVKI_DOMENOV
            } else {
                BelyeDobavki.iz(result, RuleSetCache.cached()).also { KLog.i(TAG, it.note) }.domeny
            }
            val rest = OlcRtcConfigPatch.finalViaRoom(result, OlcRtcParams.socksPort, BelyjSpisok.domeny(), BelyjSpisok.podseti(), dobavki)
            OlcRtcConfigPatch.log(rest)
            result = rest.content
        }

        // IPv6, который ушёл бы в комнату, — сразу отказ: у ноги комнаты IPv6 нет, и такие
        // соединения получали сброс уже в её соксе. Идёт после белого списка, чтобы отказ
        // встал и перед `final`, который тот уводит в селектор с комнатой.
        if (roomInConfig) {
            val v6 = OlcRtcConfigPatch.rejectIpv6ToRoom(result, OlcRtcParams.socksPort)
            OlcRtcConfigPatch.log(v6)
            result = v6.content
        }

        // WB Chat — отдельный выход со своим ядром. Ядро живёт всё время, пока служба поднята,
        // и его собственный трафик не должен уйти в собственный сокс ([WbChatConfigPatch]).
        // Правки комнаты (отказ QUIC и IPv6) кладём, только пока этот выход выбран руками или
        // его пробует / на нём стоит автомат ([wbInConfig]):
        // правило не знает, куда смотрит селектор, и постоянный отказ резал бы QUIC и IPv6
        // на обычных выходах. Комнату автомата (порт olcRTC/Телемоста) это не трогает.
        val wbPort = WbChatParams.socksPort
        if (wbPort > 0) {
            val self = WbChatConfigPatch.directForSelf(result, Application.application.packageName)
            WbChatConfigPatch.log(self)
            result = self.content
        }
        val wbInConfig = wbInConfig()
        coreWbConfig = wbInConfig
        if (wbInConfig && wbPort != OlcRtcParams.socksPort) {
            val quic = OlcRtcConfigPatch.addQuicReject(result, wbPort)
            WbChatConfigPatch.log(WbChatConfigPatch.Result(quic.content, "QUIC: ${quic.note}", quic.patched))
            result = quic.content
            val v6 = OlcRtcConfigPatch.rejectIpv6ToRoom(result, wbPort)
            WbChatConfigPatch.log(WbChatConfigPatch.Result(v6.content, "IPv6: ${v6.note}", v6.patched))
            result = v6.content
        }

        // Служебный порт ядра (Clash API) закрываем паролем устройства: без него любое
        // приложение телефона читает список соединений и переключает выход
        // ([ClashSecretPatch]). Пароль профиля, если сервер его задал, главнее.
        val clash = ClashSecretPatch.addSecret(result) { Settings.clashSecret }
        ClashSecretPatch.log(clash)
        result = clash.content
        ImenaSaytov.sekret = clash.secret

        val layout = AutoModeExits.parse(result, OlcRtcParams.socksPort)
        if (!Pult.vykl("vhody_proby")) {
            val probe = ProbeInboundPatch.addProbeInbounds(result, layout.measurable)
            ProbeInboundPatch.log(probe)
            result = probe.content
        }

        // Вход домой ([VhodDomoyPatch]): эндпоинт «Дом» и правила сетей дома — первыми. Ядро есть только вне
        // дома, так что дома «Дома» нет само собой. Пульт `dom.vhod` выключен — ничего не вписывается.
        // Ленивый «Дом» ([VhodDomoyLenivyy]): любая сборка ядра идёт без «Дома» (иначе мёртвый портал при смене
        // сети держал старт и tun ~150 с), «Дом» кладёт только пересборка, которую заказал сам объект — после
        // `started` и на портал, доказанно живой по пробе.
        val domPortal = VhodDomoyLenivyy.portalDlyaSborki()
        if (domPortal == null) {
            if (VhodDomoy.dlyaKonfiga() != null) KLog.i(TAG, "вход домой: ядро собрано без «Дома», его добавит ленивый заход после старта")
        } else {
            VhodDomoy.dlyaKonfiga()?.let { vhod ->
                val dom = VhodDomoyPatch.apply(result, vhod, domPortal)
                KLog.i(TAG, dom.note)
                if (dom.patched) VhodDomoyLenivyy.otmetitSobrannyy(domPortal)
                result = dom.content
            }
        }

        // runningConfig ставит startCore — после удачного старта, не здесь.
        return result
    }

    /**
     * Конфиг, который ядро исполняет прямо сейчас. Автомату нужен именно он, а не файл
     * профиля: закреплённые за путями входы живут только в памяти, и по файлу их не видно.
     */
    @Volatile
    private var runningConfig: String? = null

    /**
     * Наборы правил, которые просит конфиг сервера. Заполняется при каждой сборке конфига
     * и живёт до следующей: докачке нужно знать, чего в кэше не хватает, а из готового
     * конфига это уже не видно — удалённые наборы оттуда убраны.
     */
    @Volatile
    private var ruleSetRemotes: List<RuleSetLocalPatch.Remote> = emptyList()

    /**
     * Разовый честный опрос всех путей: сразу после полного старта сервиса и при каждом
     * подъёме туннеля из погашенного состояния ([resumeTunnel]).
     *
     * Это и проверка самой правки (входы поднялись, привязка работает), и первый честный
     * снимок: какой путь несёт трафик, а какой нет. Селектор при этом не трогается вообще —
     * каждый путь спрашивается через свой вход, поэтому пути можно мерить один за другим,
     * ничего не переключая.
     *
     * Результат идёт не только в лог, но и в [PathRegistry]: список выходов на экране и
     * ручной режим круга читают именно его, а не строку лога. Без этого проба честно
     * находила мёртвый путь, а человек всё равно видел «не проверяли» или «Подключено»
     * (поймано на стенде 08.08.2026).
     */
    private fun checkPathsHonestly(reason: String) {
        val content = runningConfig ?: return
        val layout = AutoModeExits.parse(content, OlcRtcParams.socksPort, WbChatParams.socksPort)
        val entries = layout.probeEntries
        if (entries.isEmpty()) {
            KLog.w(TAG, "проверка путей ($reason): закреплённых входов нет, мерить нечем")
            // Мерить нечем — но наборы правил всё равно нужны, и своя дорога у докачки
            // есть: socks самой комнаты. Раньше сюда доходила проба прямого выхода, и
            // докачка ехала на ней; выхода этого больше не меряем (см. измеряемые пути
            // в [AutoModeExits]), и без этого вызова конфиг без селектора остался бы
            // вообще без наборов.
            refreshRuleSets("проверка путей: $reason", liveProbePort = null)
            return
        }
        // Реестру нужны имена выходов, чтобы было куда положить замер. Имена обычно
        // привязывает AutoMode.start(), но при подъёме из погашенного состояния и на
        // самом первом холодном старте этот заход может случиться раньше него —
        // привязываем сами по тому же конфигу. Вызов безопасный: bindExits не трогает
        // уже собранные замеры, только имена (см. его комментарий).
        PathRegistry.bindExits(main = layout.main, room = layout.room, wb = layout.wb)
        // Автомату о новой раскладке уже сказал startCore: проверочные входы занимают
        // свободные порты, и без этого он мерил бы основной канал по номеру из прошлой
        // жизни ядра (поймано на телефоне 11.08.2026). Второй раз здесь не говорим.
        thread(name = "path-selfcheck", isDaemon = true) {
            KLog.i(TAG, "проверка путей ($reason): ${entries.size} шт., селектор не трогаем")
            // Первый путь, который проба назвала живым: по нему пойдёт докачка наборов.
            var liveEntry: AutoModeExits.Endpoint? = null
            for ((exit, entry) in entries) {
                // Цель берём из обычной ротации, а не диагностическую: раньше эта
                // проверка шла только на холодном старте, и разовый вопрос «каким
                // адресом меня видно» был дёшев. Теперь она идёт при каждом подъёме
                // туннеля, а такой запрос — редкий и потому приметный: обычные
                // проверки связи в трафике теряются, ifconfig.me нет.
                val measurement = HonestProbe.measure(entry, exit)
                KLog.i(TAG, "путь «$exit»: $measurement")
                // Ядро могли пересобрать посреди опроса (подъём туннеля → отменённая комната →
                // пересборка, 17.10.2026 23:54: две за 0,3 с), и тогда вход из прошлой его жизни
                // молчит про путь, а не за него: «Финляндия … мёртв — локальный вход не отвечает»
                // при живой Финляндии. Такой замер никуда не пишем.
                val nowEntry = runningConfig?.let { AutoModeExits.probeEntries(it)[exit] }
                if (nowEntry != entry) {
                    KLog.i(TAG, "путь «$exit»: ядро пересобрано во время опроса (вход ${entry.port} → ${nowEntry?.port}) — замер устарел, не пишу")
                    continue
                }
                val id = PathRegistry.snapshot.value.byExit(exit)?.def?.id
                if (id == null) {
                    // Реестр помнит только узел, на котором стоим; остальные узлы очереди помнит
                    // автомат — ему этот замер и нужен, чтобы не встать на мёртвый узел.
                    if (AutoMode.nodeMeasured(
                            exit,
                            live = measurement.live,
                            // Вход не принял соединение — это про наше ядро, а не про узел.
                            measured = measurement.measured && measurement.reason != HonestProbe.ENTRY_REFUSED,
                        )) {
                        KLog.i(TAG, "путь «$exit»: другой узел очереди — замер отдал автомату")
                        if (measurement.live && liveEntry == null) liveEntry = entry
                        continue
                    }
                    // Сюда попадать больше нечему: мерим ровно те выходы, которые реестр
                    // умеет помнить (см. [AutoModeExits.Layout.measurable]). Проверка
                    // остаётся сторожем — потраченная наружу проба, которую некуда
                    // положить, должна быть видна сразу, а не выясняться разбором.
                    KLog.w(TAG, "путь «$exit»: реестр не знает такого выхода, замер потерян")
                    continue
                }
                if (measurement.live) {
                    PathRegistry.alive(id, measurement.latencyMs)
                    if (liveEntry == null) liveEntry = entry
                } else if (measurement.measured) {
                    PathRegistry.dead(id, measurement.reason)
                }
                // Unmeasurable сюда не попадает: реестру сказать нечего, прошлое знание
                // не трогаем — своя же гарантия HonestProbe, повторять её тут незачем.
            }
            // Наборы правил докачиваем ровно здесь: связь уже есть и она только что
            // померена, а не предположена.
            refreshRuleSets("проверка путей: $reason", liveEntry?.port)
        }
    }

    /**
     * Достаёт недостающие наборы правил — если есть чем.
     *
     * Путь выбирается сам и в этом весь смысл. Через общий вход идти нельзя: маршруты
     * ведут как раз те правила, которых у нас ещё нет, и наш домен ушёл бы «напрямую» —
     * туда, где в урезанной сети его и срезали. Поэтому берём либо закреплённый за живым
     * путём вход ([ProbeInboundPatch]), либо socks самой комнаты: комната ходит наружу
     * своим ходом и в такой сети остаётся единственной живой дорогой.
     *
     * Отдельным потоком: зовут в том числе из-под `tunnelLock`, а качать под замком нельзя.
     */
    private fun refreshRuleSets(reason: String, liveProbePort: Int?) {
        val remotes = ruleSetRemotes
        if (remotes.isEmpty()) return
        val roomUp = OlcRtcCore.state is OlcRtcCore.State.Ready && OlcRtcCore.isRunning()
        val port = liveProbePort ?: OlcRtcParams.socksPort.takeIf { roomUp && it > 0 }
        if (port == null) {
            KLog.i(TAG, "наборы правил не докачиваем ($reason): живого пути нет, комната не поднята")
            return
        }
        thread(name = "ruleset-refresh", isDaemon = true) {
            RuleSetCache.refresh(remotes, port, reason)
        }
    }

    /**
     * Таймер живых наборов (`svoi-*`, интервал из профиля 2 минуты, решение 25.10.2026
     * «одна истина»): правка правил в панели доходит до телефона за минуты и без перезапуска
     * туннеля — новый файл ложится в кэш, ядро само перечитывает подменённый набор.
     *
     * Только пока ядро поднято: дома ядра нет, наборы ему не нужны. Качаем через общий вход
     * ядра — он смотрит туда же, куда селектор, то есть по пути, по которому сейчас ходит сам
     * человек; наш домен там ведёт в туннель страховкой ([LifelinePatch]). Общего входа нет —
     * закреплённый вход основного узла, иначе socks поднятой комнаты.
     */
    @Volatile
    private var svoiTaymer: kotlinx.coroutines.Job? = null

    @OptIn(DelicateCoroutinesApi::class)
    @Synchronized
    private fun startSvoiTaymer() {
        if (svoiTaymer?.isActive == true) return
        svoiTaymer = GlobalScope.launch(Dispatchers.IO) {
            while (true) {
                val period = RuleSetCache.shortPeriod(ruleSetRemotes)
                kotlinx.coroutines.delay(if (period > 0) period else RuleSetCache.SHORT_LIMIT / 30)
                if (period <= 0) continue
                runCatching { svoiTik() }.onFailure { KLog.w(TAG, "живые наборы: ${it.message}") }
            }
        }
    }

    @Synchronized
    private fun stopSvoiTaymer() {
        svoiTaymer?.cancel()
        svoiTaymer = null
    }

    private fun svoiTik() {
        if (serviceStopping || tunnelSuspended || Pult.vykl("svoi_taymer")) return
        val config = runningConfig ?: return
        val zhivye = RuleSetCache.shortLived(ruleSetRemotes)
        if (zhivye.isEmpty()) return
        val layout = AutoModeExits.parse(config, OlcRtcParams.socksPort, WbChatParams.socksPort)
        val roomUp = OlcRtcCore.state is OlcRtcCore.State.Ready && OlcRtcCore.isRunning()
        val port = layout.sharedProxy?.port
            ?: layout.entryFor(layout.main)?.port
            ?: OlcRtcParams.socksPort.takeIf { roomUp && it > 0 }
            ?: return
        RuleSetCache.refresh(zhivye, port, "живые наборы по таймеру", tikho = true)
    }

    /**
     * Наполнить кэш наборов, пока мы дома.
     *
     * Дома ядра нет и путей нет — мерить нечего, но интернет открыт и наш домен достижим
     * напрямую ([RuleSetCache.DIRECT]). Момент важный: кэш нужен в урезанной сети, а там
     * его уже не наполнить. Что просит конфиг — читаем из самого профиля: правку конфига
     * тут никто не накладывал, и списка наборов иначе взять неоткуда.
     */
    private fun fillRuleSetsAtHome(content: String) {
        val known = RuleSetLocalPatch.useCached(content, RuleSetCache.cached())
        if (known.remotes.isEmpty()) return
        RuleSetCache.report(known)
        ruleSetRemotes = known.remotes
        thread(name = "ruleset-refresh-home", isDaemon = true) {
            RuleSetCache.refresh(known.remotes, RuleSetCache.DIRECT, "дома, напрямую")
        }
    }

    /**
     * Гасит ядро и tun, оставляя сервис жить.
     *
     * Именно этим отличается от остановки: `stopSelf` убил бы и подписку на смену сети,
     * а тогда возвращение туннеля при уходе из дома пришлось бы чем-то будить.
     *
     * Гасить или нет — решаем по делу, а не по флагу ([TunnelFacts]): пока решал флаг,
     * любой подъём ядра мимо автомата запирал систему намертво. Флаг говорил «погашено»,
     * tun при этом висел, и каждый заход автомата упирался в честное «нечего делать».
     *
     * @return false, если гасить нечего: и флаг говорит «погашено», и на деле ничего
     *   не живо. Автомату это значит «ничего не делал».
     */
    private fun suspendTunnel(reason: String): Boolean {
        synchronized(tunnelLock) {
            val tunOpen = fileDescriptor != null
            val roomLive = OlcRtcCore.isRunning()
            if (!TunnelFacts.suspendNeeded(tunnelSuspended, tunOpen, roomLive)) return false
            if (tunnelSuspended) {
                val alive = listOfNotNull("tun".takeIf { tunOpen }, "комната".takeIf { roomLive })
                KLog.w(TAG, "туннель числился погашенным, а живо: ${alive.joinToString(", ")} — гашу по факту")
            }
            KLog.i(TAG, "туннель гасим: $reason")
            runCatching { Zapisi.perehod("tunnel_pogashen", reason, kto = "автомат") }
            // Комната без туннеля бессмысленна: дома обход делает роутер.
            roomWanted = false
            roomAhead = false
            stopOlcRtc()
            zakrytTun()
            closeService()
            tunnelSuspended = true
        }
        // Ядро снято — тиков не будет, и прошлые скорости мерили уже несуществующий путь.
        notification.detachCore()
        runBlocking(Dispatchers.Main) { notification.refresh(R.string.status_home) }
        return true
    }

    /**
     * @param roomNext следом попросят комнату — ядро сразу собирается с приложением вне tun.
     *   Иначе пересборка после входа в комнату меняет список приложений мимо сети, и Android
     *   пересоздаёт VPN-сеть под уже вошедшим ядром olcRTC ([TunnelFacts.selfOutsideTun]).
     * @return false, если туннель и так был поднят.
     */
    private fun resumeTunnel(reason: String, roomNext: Boolean): Boolean {
        // Весь подъём — под одним замком с гашением. Раньше замок брался только на флаги, а
        // пересборка шла снаружи: параллельное гашение (дом) видело «числится погашенным, а
        // живо», гасило по факту, после чего подъём ставил «поднято» на погашенном tun — и
        // дома туннель больше не гасился до следующего решения автомата (разбор 07.11.2026,
        // гонка «б»). Теперь гашение и подъём идут строго по очереди, в порядке вызовов.
        synchronized(tunnelLock) {
            if (!tunnelSuspended) return false
            KLog.i(TAG, "туннель поднимаем: $reason" + if (roomNext) " (следом комната — приложение сразу вне tun)" else "")
            runCatching { Zapisi.perehod("tunnel_podnyat", reason, kto = "автомат") }
            roomAhead = roomNext
            // Для фоновых работ туннель уже поднимается: флаг снимется только после подъёма
            // ядра, а посылку под смену сети начинать нельзя именно сейчас.
            tunnelPogashen = false
            // Комнату вместе с туннелем не поднимаем: понадобится — попросят отдельно. Выбранную
            // руками поднимаем параллельно, своим потоком, как на старте сервиса: вход в чужой
            // звонок стоит до полутора минут, и держать на нём замок нельзя.
            if (roomWanted) thread(name = "olcrtc-warmup", isDaemon = true) { startOlcRtcIfEnabled() }
            try {
                restartCore("подъём из погашенного: $reason")
                tunnelSuspended = false
            } catch (e: Exception) {
                // Сервис не роняем: сеть могла ещё не устояться, следующий заход попробует снова.
                KLog.w(TAG, "туннель не поднялся ($reason): ${e.message}")
                runCatching { Zapisi.perehod("tunnel_ne_podnyat", "$reason: ${e.message}", kto = "автомат") }
                tunnelPogashen = tunnelSuspended
                return false
            }
        }
        // Ядро только что поднялось начисто — реестр путей пуст или помнит прошлую
        // сессию. Тот же честный опрос, что и на холодном старте: без него реестр
        // оставался бы пустым до первого обычного захода автомата, а тот при ручном
        // выборе выхода основной канал вообще не мерит (round() при выключенном
        // автомате трогает только комнату). Раньше эта проверка шла лишь при полном
        // старте сервиса — при подъёме из погашенного состояния не запускалась ни разу
        // (лог «туннель поднимаем: автомат выключен человеком», реестр пуст).
        checkPathsHonestly("подъём из погашенного: $reason")
        // Ядро снова живо — цепляемся к его тикам. Без этого сессия, начатая дома,
        // так и осталась бы без скоростей, а текст замер бы на «Работает».
        notification.attachCore()
        runBlocking(Dispatchers.Main) { notification.refresh(R.string.status_started) }
        return true
    }

    /**
     * Пересобирает ядро с текущим конфигом. В отличие от [serviceReload0] не роняет
     * сервис при неудаче: сюда приходят из автомата, где неудача — это просто «ещё раз
     * через минуту», а не повод выключить всё.
     *
     * ПРО УТЕЧКУ tun. Здесь её нет и лечить её отсюда нечем — проверено замерами
     * 13.08.2026, см. [VPNService.awaitOldTunGone]. Порядок закрытия тут уже верный:
     * своя копия дескриптора снимается до того, как ядро откроет новый интерфейс, а свою
     * копию (`dup`) нативная сторона закрывает сама, гася прежний экземпляр внутри
     * [io.nekohasekai.libbox.CommandServer.startOrReloadService]. Отдельное «полное
     * закрытие» перед пересборкой ([CommandServer.closeService] на пути гашения комнаты)
     * пробовали — стало ХУЖЕ: 3 утёкших интерфейса из 6 переходов против 1 из 6 без него,
     * поэтому его тут нет.
     */
    private fun restartCore(reason: String) {
        // Последний рубеж для всех путей пересборки (подъём комнаты, её гашение, подъём
        // туннеля): после стопа командный сервер закрыт, и новое ядро осталось бы сиротой
        // на 127.0.0.1:2412.
        // Флаг погашенного туннеля здесь не передаём: подъём туннеля зовёт пересборку ещё
        // при поднятом флаге и снимает его только после.
        if (!TunnelFacts.rebuildAllowed(serviceStopping, suspendedFlag = false)) {
            error("сервис останавливается — ядро не пересобираю")
        }
        val profile = runBlocking { ProfileManager.get(Settings.selectedProfile) }
            ?: error("профиль не выбран")
        val content = File(profile.typed.path).readText()
        if (content.isBlank()) error("конфиг пуст")
        lastProfileName = profile.name
        // Свою копию дескриптора НЕ закрываем: новый экземпляр ядра получит либо тот же tun
        // (снимок не изменился), либо новый, поднятый при открытом прежнем — и только потом
        // прежний закроется ([VPNService.openTun]). Закрывать здесь, как раньше, значило
        // сносить VPN-сеть Android на каждой пересборке и держать окно без туннеля.
        fileDescriptor?.let { KLog.i(TAG, "пересборка ядра: прежний tun (${runCatching { it.fd }.getOrNull()}) держим до подъёма нового") }
        startCore(content, reason)
        // Файл прочитан заново — отложенному перечитыванию применять больше нечего.
        if (profileReloadPending) {
            profileReloadPending = false
            KLog.i(TAG, "отложенный конфиг применён при пересборке ядра")
        }
    }

    /**
     * Поднимает или гасит ядро комнаты по требованию.
     *
     * Вызов идемпотентный: если комната уже в нужном состоянии, ничего не происходит и
     * возвращается false. Это важно — автомат зовёт этот метод каждым заходом, и мигать
     * видеозвонком от повторного «оставь как есть» нельзя.
     *
     * Ядро мало поднять (и мало погасить): пока комната работает, конфигу нужен запрет
     * QUIC — через SOCKS5 комнаты UDP не ходит. Значит правка живёт ровно столько же,
     * сколько сама комната, и пересборка ядра обязательна в обе стороны.
     *
     * Подъём при этом **не блокирует того, кто попросил**: вход в чужой видеозвонок
     * стоит до полутора минут, и пока он шёл в потоке автомата, автомат не делал ни одного
     * захода — экран и шторка замирали на 69 секунд (замер 08.08.2026). Поэтому подъём
     * уходит в свой поток, наверх сразу возвращается [AutoMode.RoomAck.Raising], а итог
     * приезжает двумя путями: в реестр путей — через [RoomNote], и в автомат — вызовом
     * [AutoMode.onCoreRebuilt], который будит заход, не дожидаясь его ритма.
     *
     * Гашение осталось синхронным: оно быстрое, и ждать его не больно.
     *
     * @return чем кончилась просьба. Разница между «не стал спрашивать» и «не встала»
     *   стоит двух минут простоя — см. [AutoMode.RoomAck].
     */
    /** Последняя неудача подъёма комнаты — это отвергнутый носителем токен? */
    private fun tokenOtvergnutNow(): Boolean =
        OlcRtcCore.lastError?.let { OlcRtcCore.tokenOtvergnut(it) } == true

    /**
     * Сходить к своему серверу за свежим токеном комнаты.
     *
     * @return `true`, если токен действительно сменился и есть смысл пробовать снова.
     *   `false` — сервер недоступен (обычное дело под белым списком) или отдал тот же.
     */
    private fun obnovitTokenKomnaty(): Boolean {
        val now = System.currentTimeMillis()
        if (now - tokenRefreshedAt < TOKEN_REFRESH_PAUSE_MILLIS) return false
        tokenRefreshedAt = now
        val bylo = OlcRtcParams.resolve().wbToken
        KLog.i(TAG, "комната не встала из-за токена — спрашиваю свежий у сервера")
        runCatching { Zapisi.perehod("token_otvergnut", "носитель отверг токен комнаты") }
        runCatching { runBlocking { SubscriptionRefresh.loadInfo() } }
            .onFailure { KLog.w(TAG, "за токеном сходить не вышло: ${it.message}") }
        val stalo = OlcRtcParams.resolve().wbToken
        val smenilsya = !stalo.isNullOrBlank() && stalo != bylo
        KLog.i(TAG, if (smenilsya) "токен комнаты обновлён — пробую поднять ещё раз" else "токен прежний, второй заход не делаю")
        return smenilsya
    }

    /**
     * Нужен ли конфиг под комнату, если собирать ядро прямо сейчас.
     *
     * Комната «нужна» — это просьба про неё ([roomWanted]), подъём туннеля ради неё
     * ([roomAhead]) или уже поднятое ядро комнаты. Поиск пути сюда не входит: увести
     * `final` в комнату, которой нет, значит закрыть дорогу и остаткам трафика.
     */
    private fun roomInConfig(): Boolean = Settings.olcrtcEnabled && OlcRtcParams.komnataRazreshenaPultom &&
        (roomWanted || roomAhead || OlcRtcCore.state is OlcRtcCore.State.Ready)

    /**
     * Нужны ли правки под выход WB Chat ([TunnelFacts.wbInConfig]): он есть и выбран руками —
     * как раньше, — либо его пробует или на нём стоит автомат ([AutoMode.wbWanted]).
     */
    private fun wbInConfig(): Boolean = TunnelFacts.wbInConfig(
        available = WbChatParams.available,
        auto = Settings.autoModeEnabled,
        manualExit = Settings.manualExitName,
        wbTag = WbChatParams.tag,
        autoWantsWb = runCatching { AutoMode.wbWanted() }.getOrDefault(false),
    )

    /**
     * Готовит ядро к выходу WB по просьбе автомата: собрано не под нынешнее состояние (правки
     * WB ещё не легли) — пересобирает ([resyncCore]). Идёт ДО выбора выхода WB и до подъёма её
     * ядра: пересборка закрывает tun, а звонок, собранный раньше неё, мог через него ходить
     * (мимо tun его адреса уводит только Android 13+, [WbChatConfigPatch.TUN_EXCLUDE]).
     *
     * @return true, если ядро пересобрали — выбор в селекторе надо выставить заново.
     */
    private fun prepareCoreForWb(reason: String): Boolean = synchronized(tunnelLock) {
        if (serviceStopping || tunnelSuspended) return@synchronized false
        resyncCore("комната WB: $reason")?.changed == true
    }

    /**
     * Присмотр за ядром WB Chat: держит его, пока служба поднята, туннель не погашен и
     * выход WB выбран руками или нужен автомату ([wbInConfig]). Не нужен — ядро погашено: звонок WB с
     * 16 каналами иначе висел фоном при любом выходе (замер 15.10: «Комната WB · готов»
     * при выбранных Нидерландах), жёг мобильный трафик и при смене сети сбивал звонок
     * другого ядра того же аккаунта.
     */
    private fun startWbChat() {
        runCatching {
            if (Pult.vykl("wb_chat")) {
                KLog.i(TAG, "WB Chat выключен пультом — ядро не поднимаю")
                return
            }
            WbChatWatchdog.start(
                wanted = {
                    // Автомату ядро WB поднимаем, только когда sing-box уже собран под неё
                    // ([prepareCoreForWb]): пересборка после входа в звонок могла бы его порвать.
                    // Ручной выбор — как был.
                    !serviceStopping && !tunnelSuspended && wbInConfig() &&
                        (!Settings.autoModeEnabled || coreWbConfig)
                },
            )
        }.onFailure { KLog.w(TAG, "WB Chat: присмотр не запустился: ${it.message}") }
    }

    private fun stopWbChat() {
        runCatching { WbChatWatchdog.stop() }
            .onFailure { KLog.w(TAG, "WB Chat: остановка сорвалась: ${it.message}") }
    }

    /** Выводить ли приложение из tun, если собирать ядро прямо сейчас. */
    private fun selfOutsideTunNow(): Boolean = TunnelFacts.selfOutsideTun(
        vpn = service is VpnService,
        roomWanted = roomWanted,
        roomAhead = roomAhead,
        roomReady = OlcRtcCore.state is OlcRtcCore.State.Ready,
        roomSought = runCatching { AutoMode.roomSoughtForTun() }.getOrDefault(false),
    )

    /**
     * Ядро собрано не под то, что нужно сейчас (комната не встала или больше не нужна) —
     * пересобрать ([TunnelFacts.coreConfigStale]). Звать под [tunnelLock].
     *
     * @return `null`, если пересобирать не нужно.
     */
    private fun resyncCore(reason: String): AutoMode.RoomAck? {
        val busy = roomRaising || OlcRtcWatchdog.restarting || OlcRtcCore.state is OlcRtcCore.State.Starting
        // Выход WB Chat выбрали или сняли руками — правки под него разошлись с ядром. Без
        // параметров WB Chat обе стороны всегда false, и для остальных всё как раньше.
        val wbStale = !busy && coreWbConfig != wbInConfig()
        if (!wbStale && !TunnelFacts.coreConfigStale(
                coreRoomConfig, coreSelfOutsideTun, roomInConfig(), selfOutsideTunNow(), busy, profileReloadPending,
            )
        ) {
            return null
        }
        KLog.i(TAG, "ядро собрано не под то, что нужно сейчас ($reason) — пересобираю")
        return runCatching {
            restartCore("под текущее состояние: $reason")
            AutoMode.RoomAck.Changed
        }.getOrElse {
            KLog.w(TAG, "пересборка ядра под текущее состояние не удалась: ${it.message}")
            AutoMode.RoomAck.Failed
        }
    }

    /**
     * Готовит ядро к входу в комнату: если работающее собрано не под неё, пересобирает.
     * Звать под [tunnelLock].
     *
     * Это единственная пересборка на пути подъёма комнаты, и она идёт ДО входа — после
     * входа пересборка рвёт уже собранную сессию ([TunnelFacts.coreConfigStale]).
     *
     * @return true, если ядро пересобрали.
     */
    private fun prepareCoreForRoom(reason: String): Boolean {
        if (serviceStopping || tunnelSuspended) return false
        if (!TunnelFacts.coreConfigStale(
                coreRoom = coreRoomConfig,
                coreSelfOutside = coreSelfOutsideTun,
                wantRoom = roomInConfig(),
                wantSelfOutside = selfOutsideTunNow(),
                roomBusy = false,
                // Перечитывание отложили до выхода из комнаты, а вход ещё не начался —
                // новый конфиг кладём сейчас, иначе он ждал бы конца уже следующего звонка.
                profileOutdated = profileReloadPending,
            )
        ) {
            return false
        }
        KLog.i(TAG, "ядро собрано не под комнату ($reason) — пересобираю до входа")
        return runCatching {
            restartCore("под комнату ($reason)")
            true
        }.getOrElse {
            KLog.w(TAG, "пересборка ядра до входа не удалась: ${it.message}")
            false
        }
    }

    private fun setRoomWanted(wanted: Boolean, reason: String): AutoMode.RoomAck {
        // Туннель ради комнаты уже поднят, дальше решает сама просьба.
        roomAhead = false
        // Поднимать нечего, если параметров комнаты нет или человек нажал аварийный
        // выключатель. Гасить — можно всегда.
        if (wanted && !OlcRtcParams.roomAllowed) {
            KLog.i(TAG, "комната не поднимается ($reason): комната выключена или нет её параметров")
            return AutoMode.RoomAck.Unavailable
        }
        synchronized(tunnelLock) {
            if (tunnelSuspended) {
                // Дома туннеля нет, поднимать комнату некуда и незачем.
                // Причину пишем вслух: этот отказ выглядит в логе как «попробовал поднять
                // и через семь миллисекунд не встала», и час разбирательств 08.08.2026
                // ушёл ровно на то, чтобы понять — комнату никто и не пробовал поднимать.
                KLog.i(TAG, "комната не поднимается ($reason): туннель погашен")
                roomWanted = false
                return AutoMode.RoomAck.NoTunnel
            }
            if (wanted && roomRaising) {
                KLog.i(TAG, "комната уже поднимается ($reason) — второй раз не прошу")
                // Просьбу подтверждаем: её могли отозвать, а подъём смотрит на этот флаг.
                roomWanted = true
                return AutoMode.RoomAck.Raising
            }
            // Присмотр сам гасит и поднимает ядро. Заход автомата видел в этот момент
            // «комната не поднята» и запускал свой подъём параллельно, а `OlcRtcCore.start`
            // гасит чужой запуск — два подъёма рвали друг друга.
            if (wanted && (OlcRtcWatchdog.restarting || OlcRtcCore.state is OlcRtcCore.State.Starting)) {
                KLog.i(TAG, "комнату сейчас поднимает присмотр ($reason) — второй подъём не запускаю")
                // roomWanted здесь не трогаем: подъём присмотра может провалиться, и флаг остался бы
                // true при лежащей комнате. Присмотр отменяется собственным roomNeeded().
                return AutoMode.RoomAck.Raising
            }
            val up = OlcRtcCore.state is OlcRtcCore.State.Ready && OlcRtcCore.isRunning()
            roomWanted = wanted
            if (wanted == up) {
                // Комната не встала или погашена раньше, а ядро осталось собранным под неё.
                if (!wanted) resyncCore(reason)?.let { return it }
                KLog.i(TAG, "комната уже ${if (up) "поднята" else "погашена"} ($reason) — оставляю как есть")
                return AutoMode.RoomAck.Unchanged
            }

            if (wanted) {
                // Сперва занимаем подъём, потом ещё раз смотрим на присмотр. Он делает то
                // же в обратную сторону (свой флаг, потом наш), поэтому проверка выше и его
                // старт не могут разминуться так, чтобы два подъёма пошли разом.
                roomRaising = true
                if (OlcRtcWatchdog.restarting) {
                    roomRaising = false
                    KLog.i(TAG, "комнату сейчас поднимает присмотр ($reason) — второй подъём не запускаю")
                    return AutoMode.RoomAck.Raising
                }
                KLog.i(TAG, "комната нужна ($reason) — поднимаю ядро отдельным потоком")
                // Реестр узнаёт про подъём сразу, а не когда автомат дойдёт до своей записи:
                // на круге и в шторке это и есть «Поднимаю комнату».
                RoomNote.raising()
                thread(name = "olcrtc-raise", isDaemon = true) { raiseRoom(reason) }
                return AutoMode.RoomAck.Raising
            }

            KLog.i(TAG, "комната больше не нужна ($reason) — гашу ядро")
            // Выход уводим до гашения: между остановкой ядра комнаты и пересборкой
            // основного ядра селектор ещё смотрел в её сокс.
            AutoMode.roomLost("комната больше не нужна: $reason")
            stopOlcRtc()
            return runCatching {
                restartCore("комната больше не нужна: $reason")
                AutoMode.RoomAck.Changed
            }.getOrElse {
                KLog.w(TAG, "пересборка ядра под комнату не удалась: ${it.message}")
                AutoMode.RoomAck.Failed
            }
        }
    }

    /**
     * Собственно подъём комнаты — целиком в своём потоке.
     *
     * Замок берётся только на пересборку ядра, а не на сам подъём: держать его полторы
     * минуты значило бы заморозить и гашение туннеля, и уход домой.
     */
    private fun raiseRoom(reason: String) {
        // Ядро под комнату собираем ДО входа в неё. Пересборка закрывает прежний tun, и
        // Android сносит VPN-сеть, а новую заводит заново; сделанная после входа, она
        // попадает в собранную сессию — ядро комнаты видит смену сети, LiveKit
        // перезапускает ICE, данные стоят десятки секунд (эмулятор, 2 входа из 6).
        // Обычно пересобирать нечего: подъём туннеля ради комнаты уже собрал ядро так же.
        // Пересборка сбрасывает выбор в селекторе — автомату об этом скажет сам startCore.
        synchronized(tunnelLock) { prepareCoreForRoom(reason) }

        startOlcRtcIfEnabled()
        // Носитель отверг токен — пробуем забрать свежий у сервера и подняться ещё раз.
        // Сам по себе повтор бесполезен: отвечает не сеть, а WbStream, и будет отвечать
        // так же, пока токен не сменится. А вот новый токен на сервере к этому моменту
        // уже может лежать: 12.09.2026 он лежал там три часа, пока телефон долбился
        // старым. Пробуем один раз и не чаще, чем раз в [TOKEN_REFRESH_PAUSE_MILLIS]:
        // под белым списком сервер подписки недоступен, и долбиться в него незачем.
        if (tokenOtvergnutNow() && obnovitTokenKomnaty()) {
            startOlcRtcIfEnabled()
        }
        // Пересборка в ветке «комната не встала» меняет порт и выбор в селекторе — автомату
        // об этом знать так же, как и на успешном пути (16.10.2026 на улице: без этого он
        // мерил основной канал по старому порту, «локальный вход не отвечает» → ложный
        // «основной мёртв» → новый круг подъёма комнаты в 14:08:35, 14:33:40, 14:33:52).
        val rebuilt = synchronized(tunnelLock) {
            roomRaising = false
            when {
                OlcRtcCore.state !is OlcRtcCore.State.Ready -> {
                    KLog.w(TAG, "комната не встала ($reason): ${OlcRtcCore.lastError}")
                    roomWanted = false
                    // Ядро осталось собранным под комнату, которой нет: `final` уводил бы
                    // остатки трафика в её мёртвый сокс. Возвращаем к тому, что есть.
                    // Сервис останавливают или туннель погасили: пересборка подняла бы tun там, где его не ждут.
                    // Автомату о пересборке скажет сам startCore.
                    if (!serviceStopping && !tunnelSuspended) resyncCore("комната не встала: $reason")
                    false
                }

                // Пока поднимались, туннель успели погасить (ушли домой, выключили автомат).
                // Комната без туннеля бессмысленна, и оставить её висеть нельзя — это ровно
                // тот круглосуточный чужой видеозвонок, которого схема избегает.
                serviceStopping -> {
                    KLog.i(TAG, "комната встала, но сервис за это время остановили ($reason) — гашу её, ядро не пересобираю")
                    roomWanted = false
                    stopOlcRtc()
                    false
                }

                tunnelSuspended -> {
                    KLog.i(TAG, "комната встала, но туннель за это время погасили ($reason) — гашу её")
                    roomWanted = false
                    stopOlcRtc()
                    false
                }

                // Ядро уже собрано под комнату — второй раз его не трогаем.
                else -> true
            }
        }
        // Что бы ни вышло — реестр узнаёт об этом сразу, не дожидаясь круга автомата.
        RoomNote.note()
        if (!rebuilt) return
        // Комната встала — в урезанной сети это единственная дорога наружу, и именно
        // сейчас появляется возможность дотянуть недостающие наборы правил.
        refreshRuleSets("комната поднята ($reason)", null)
        // Ядро пересобрано у автомата за спиной: его выбор в селекторе сброшен, и ждать
        // очередного шага ритма незачем — комната уже стоит.
        AutoMode.onCoreRebuilt("комната поднята ($reason)")
    }

    /**
     * Гасим ПОСЛЕ sing-box: пока он жив, он может ходить в этот socks.
     *
     * Присмотр снимаем первым: иначе обычная остановка выглядит для него как упавший
     * канал, и он полезет поднимать ядро обратно ровно в момент выключения.
     */
    private fun stopOlcRtc() {
        runCatching { OlcRtcWatchdog.stop() }
            .onFailure { KLog.w(TAG, "olcRTC: присмотр не снялся: ${it.message}") }
        runCatching { OlcRtcCore.stop() }
            .onFailure { KLog.w(TAG, "olcRTC: остановка сорвалась: ${it.message}") }
    }

    override fun serviceStop() {
        // Это ядро само попросило остановиться — то есть внутри у него что-то кончилось.
        // Отличать это от выключения человеком обязательно, иначе «сеть отвалилась» и
        // «человек нажал» в журнале одно и то же.
        //
        // Раньше здесь закрывался tun и гасилось ядро, а служба и автомат оставались жить:
        // «зомби» без туннеля, из которого обратной дороги не было (подъём требует флага
        // «погашено», а он не ставился). Просьба приходит командой клиента к ядру
        // (`daemon` → `platformHandler.ServiceStop`), и честный ответ на неё — остановить
        // службу целиком: человек видит «выключено», а самоподъём ([Samopodem]) её не вернёт,
        // потому что остановка стирает «включено человеком».
        KLog.w(TAG, "ядро попросило остановить сервис — останавливаю службу целиком")
        runCatching { Zapisi.perehod("yadro_ostanovilos", "ядро попросило остановить сервис", kto = "ядро") }
        val stopped = runBlocking(Dispatchers.Main) { stopService("ядро: попросило остановить сервис") }
        if (stopped) return
        // Служба ещё не дошла до «запущена» (стоп посреди старта): штатной остановке не за что
        // взяться, остаётся прежний путь — снять tun и ядро, старт сам упрётся и доедет аварией.
        KLog.w(TAG, "служба ещё не запущена (${status.value}) — снимаю tun и ядро")
        notification.close()
        status.postValue(Status.Starting)
        synchronized(tunnelLock) {
            zakrytTun()
            closeService()
        }
    }

    override fun serviceReload() {
        // Отметку забираем сразу: она относится ровно к этому вызову.
        val askedAt = reloadByHumanAt
        reloadByHumanAt = 0L
        val byHuman = TunnelFacts.reloadByHuman(askedAt, SystemClock.elapsedRealtime(), RELOAD_BY_HUMAN_WINDOW_MILLIS)
        runBlocking {
            serviceReload0(byHuman)
        }
    }

    /**
     * @param byHuman перечитать попросил человек — применяем сразу и при живой комнате
     *   ([TunnelFacts.reloadDeferred]).
     */
    suspend fun serviceReload0(byHuman: Boolean = false) {
        val selectedProfileId = Settings.selectedProfile
        if (selectedProfileId == -1L) {
            stopAndAlert(Alert.EmptyConfiguration)
            return
        }

        val profile = ProfileManager.get(selectedProfileId)
        if (profile == null) {
            stopAndAlert(Alert.EmptyConfiguration)
            return
        }

        val content = File(profile.typed.path).readText()
        if (content.isBlank()) {
            stopAndAlert(Alert.EmptyConfiguration)
            return
        }
        lastProfileName = profile.name
        // Дома ядра нет намеренно: обход делает роутер, туннель на телефоне лишний.
        // Перечитывание конфига (расписание UpdateProfileWork, обновление подписки,
        // экран настроек) поднимало ядро обратно мимо автомата и мимо флага. Дальше
        // автомат считал туннель погашенным, на каждом заходе звал гашение, а то честно
        // отвечало «уже погашено» и ничего не делало — tun висел до ручного выключения,
        // и выглядело это как «сам включился и не выключается».
        // Новый конфиг не теряется: при следующем подъёме restartCore читает файл заново.
        // Решение и сама пересборка — под одним замком с гашением и подъёмом туннеля. Раньше
        // `startCore` шёл снаружи замка, и автомат мог гасить tun посреди пересборки или
        // поднимать поверх неё (разбор 07.11.2026, гонка «а»). Внутри замка нет ничего
        // приостанавливаемого: аварийный останов — снаружи, по итогу.
        var oshibka: Exception? = null
        val sdelano = synchronized(tunnelLock) {
            if (tunnelSuspended) {
                KLog.i(TAG, "конфиг перечитан, но мы дома — ядро не поднимаем")
                fillRuleSetsAtHome(content)
                return@synchronized true
            }
            if (serviceStopping) {
                KLog.i(TAG, "конфиг перечитан, но сервис останавливается — ядро не пересобираю")
                return@synchronized true
            }
            // Комната живая или входит: перечитывание — это пересборка, и посреди звонка она
            // может сменить tun (см. [TunnelFacts.coreConfigStale]). Расписание и обновление
            // подписки ждут: при выходе из комнаты ядро пересобирается и так, а подъём комнаты
            // заново кладёт новый конфиг ещё до входа.
            val roomLive = OlcRtcCore.isRunning()
            val roomBusy = roomRaising || OlcRtcWatchdog.restarting || OlcRtcCore.state is OlcRtcCore.State.Starting
            if (TunnelFacts.reloadDeferred(roomLive, roomBusy, byHuman)) {
                profileReloadPending = true
                KLog.i(
                    TAG,
                    "конфиг перечитан, но комната ${if (roomLive) "работает" else "поднимается"} — " +
                        "ядро не пересобираю, применю при выходе из комнаты",
                )
                return@synchronized true
            }
            if (byHuman && (roomLive || roomBusy)) {
                KLog.i(TAG, "конфиг перечитать попросил человек — пересобираю ядро при живой комнате")
            }
            try {
                startCore(content, if (byHuman) "конфиг перечитан по просьбе человека" else "конфиг перечитан")
                profileReloadPending = false
            } catch (e: Exception) {
                oshibka = e
            }
            false
        }
        if (sdelano) return
        val e = oshibka
        if (e != null) {
            stopAndAlert(Alert.CreateService, e.message)
            return
        }

        if (commandServer.needWIFIState()) {
            val wifiPermission =
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    android.Manifest.permission.ACCESS_FINE_LOCATION
                } else {
                    android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
                }
            if (!service.hasPermission(wifiPermission)) {
                stopAndAlert(Alert.RequestLocationPermission)
                return
            }
        }
    }

    override fun getSystemProxyStatus(): SystemProxyStatus? {
        val status = SystemProxyStatus()
        if (service is VPNService) {
            status.available = service.systemProxyAvailable
            status.enabled = service.systemProxyEnabled
        }
        return status
    }

    override fun setSystemProxyEnabled(isEnabled: Boolean) {
        // Эту команду шлёт только переключатель на экране — это всегда человек.
        runBlocking {
            serviceReload0(byHuman = true)
        }
    }

    @RequiresApi(Build.VERSION_CODES.M)
    private fun serviceUpdateIdleMode() {
        if (Application.powerManager.isDeviceIdleMode) {
            commandServer.pause()
        } else {
            commandServer.wake()
        }
    }

    /** @return false, если останавливать нечего: служба не в состоянии «запущена». */
    @OptIn(DelicateCoroutinesApi::class)
    private fun stopService(kto: String): Boolean {
        if (status.value != Status.Started) return false
        KLog.i(TAG, "сервис останавливается (кто: $kto)")
        runCatching { Zapisi.perehod("servis_ostanovlen", "сервис останавливается", kto = kto) }
        // Флаг «служба жила» снимаем до разбора, а не после: смерть процесса посреди
        // штатной остановки (закрытие ядра) — не падение пульта.
        Pult.sluzhbaOstanovlena()
        serviceStopping = true
        status.value = Status.Stopping
        if (receiverRegistered) {
            service.unregisterReceiver(receiver)
            receiverRegistered = false
        }
        notification.close()
        // Автомат снимаем первым: иначе обычное выключение выглядит для него как
        // обстановка, в которой надо срочно что-то поднять.
        AutoMode.stop()
        io.nekohasekai.sfa.bg.pult.PultSvyaz.stop()
        stopSvoiTaymer()
        // Сервис уходит — его protect(fd) больше ничего не делает, и держать крючок
        // значит обещать пробам защиту, которой уже нет.
        ProbeSocket.useProtector(null)
        GlobalScope.launch(Dispatchers.IO) {
            DefaultNetworkListener.stop(AutoMode)
            DefaultNetworkMonitor.stop()
            // Под тем же замком, что и пересборка ядра: если комната пересобирает ядро
            // прямо сейчас, закрываем уже результат, а не до него. Дескриптор tun — тоже
            // под замком: иначе пересборка могла отдать ядру номер, который мы только что закрыли.
            synchronized(tunnelLock) {
                zakrytTun()
                closeService()
                commandServer.apply {
                    close()
//                Seq.destroyRef(refnum)
                }
            }
            stopOlcRtc()
            stopWbChat()
            runCatching { CoreLog.stop() }
            runCatching { Zapisi.stop() }
            Settings.startedByUser = false
            zhiva = false
            withContext(Dispatchers.Main) {
                KLog.i(TAG, "сервис остановлен")
                status.value = Status.Stopped
                Pult.sluzhbaOstanovlena()
                service.stopSelf()
                if (otlozhennyyStart) {
                    otlozhennyyStart = false
                    KLog.i(TAG, "включить просили во время остановки — запускаю")
                    runCatching { BoxService.start() }
                        .onFailure { KLog.w(TAG, "запуск после остановки не прошёл: ${it.javaClass.simpleName}: ${it.message}") }
                }
            }
        }
        return true
    }

    private fun closeService() {
        runCatching {
            commandServer.closeService()
        }.onFailure {
            commandServer.setError("android: close service: ${it.message}")
        }
    }

    private suspend fun stopAndAlert(type: Alert, message: String? = null) {
        // Аварийный останов уходил только всплывашкой в приложение. В журнале от него
        // не оставалось ни строки — то есть падение старта и падение ядра выглядели
        // одинаково: «сервис просто выключился».
        KLog.w(TAG, "аварийный останов: $type${message?.let { " — $it" }.orEmpty()}")
        runCatching {
            Zapisi.perehod("avariynyy_ostanov", "$type${message?.let { " — $it" }.orEmpty()}", kto = "приложение")
        }
        serviceStopping = true
        Settings.startedByUser = false
        zhiva = false
        AutoMode.stop()
        io.nekohasekai.sfa.bg.pult.PultSvyaz.stop()
        stopSvoiTaymer()
        ProbeSocket.useProtector(null)
        synchronized(tunnelLock) { zakrytTun() }
        DefaultNetworkListener.stop(AutoMode)
        DefaultNetworkMonitor.stop()
        if (::commandServer.isInitialized) {
            closeService()
            commandServer.close()
        }
        stopOlcRtc()
        stopWbChat()
        // Ядро могло подняться и до аварии (CoreLog.start() зовётся раньше конца startService()).
        // Без этой строки объект остаётся «занят» навсегда — следующие старты сервиса
        // журнал ядра молча пропускают, потому что start() видит живой client и выходит.
        runCatching { CoreLog.stop() }
        withContext(Dispatchers.Main) {
            if (receiverRegistered) {
                service.unregisterReceiver(receiver)
                receiverRegistered = false
            }
            notification.close()
            binder.broadcast { callback ->
                callback.onServiceAlert(type.ordinal, message)
            }
            status.value = Status.Stopped
            Pult.sluzhbaOstanovlena()
            service.stopSelf()
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    internal fun onStartCommand(intent: Intent?): Int {
        // Без интента службу подняла сама система: процесс был убит, а служба «липкая»
        // (START_STICKY). Человек при этом ничего не нажимал — поднимать ли ядро, решает
        // [Samopodem] ниже, уже с настройками в руках.
        val perezapusk = intent == null
        // Уведомление поднимаем ПЕРВОЙ строкой, до журнала, до защиты сокетов и до любой
        // корутины. Система даёт от `startForegroundService` до `startForeground` пять
        // секунд и убивает процесс, если не успели. Раньше подъём стоял в самом конце
        // цепочки (открытие базы, командный сервер, возврат на главный поток), а при
        // повторной команде на запуск не случался вовсе — из-за раннего выхода ниже.
        // 12.09.2026 система убила приложение дважды за день, в 12:02 и в 15:17, и
        // вместе со вторым разом на пять часов встала очередь фоновых работ: журналы
        // перестали уезжать, а протухший токен комнаты стало нечем заменить.
        // Имя профиля здесь ещё не известно — его допишет `startService()`, который
        // зовёт `show()` повторно.
        //
        // На Android 12+ `startForeground()` из фона может быть отклонён
        // (ForegroundServiceStartNotAllowedException): при липком перезапуске это значит,
        // что служба фоновая и система погасит её через минуту — ядро на ней не поднимаем.
        val vPerednemPlane = runCatching { notification.show(lastProfileName, R.string.status_starting) }
            .onFailure { KLog.w(TAG, "служба переднего плана не поднялась: ${it.javaClass.simpleName}: ${it.message}") }
            .isSuccess
        // Журнал мог не открыться на старте процесса (телефон ещё не разблокирован после
        // перезагрузки) — здесь хранилище уже наверняка доступно. Живую запись повторный
        // вызов не трогает.
        runCatching { AppLog.start(Application.application) }
        // Записи переходов нужны и дома, где ядра нет: «кто погасил / поднял туннель».
        runCatching { Zapisi.start() }
        komandaPrishlaAt = SystemClock.elapsedRealtime()
        if (status.value != Status.Stopped) {
            if (status.value == Status.Stopping && !perezapusk) {
                KLog.i(TAG, "команда на запуск во время остановки — запущу, когда служба остановится")
                otlozhennyyStart = true
            }
            return Service.START_STICKY
        }
        KLog.i(
            TAG,
            if (perezapusk) "служба поднята системой без команды (липкий перезапуск после смерти процесса)" else "команда на запуск сервиса",
        )
        zhiva = true
        // Для фоновых работ новый запуск начинается с непогашенного туннеля (дома его погасит
        // startService()): прежнее «погашено» прошлой службы к этому подъёму не относится.
        tunnelPogashen = false
        if (!perezapusk) runCatching { AvtoVozvrat.ubratUvedomlenie(Application.application) }
        serviceStopping = false
        otlozhennyyStop = null
        otlozhennyyStart = false
        status.value = Status.Starting
        // Ставим до всего остального: дома ядро не поднимается вовсе, а проба «мы дома»
        // идёт с первого же захода — и защита ей нужна ровно тогда же.
        installProbeProtector()

        if (!receiverRegistered) {
            ContextCompat.registerReceiver(
                service,
                receiver,
                IntentFilter().apply {
                    addAction(Action.SERVICE_CLOSE)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
                    }
                },
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
        }

        GlobalScope.launch(Dispatchers.IO) {
            if (perezapusk) {
                // Настройки — Room, читаем здесь, а не на главном потоке.
                val hotel = runCatching { Settings.startedByUser }.getOrDefault(false)
                val vpnRazreshenie = service !is VpnService ||
                    runCatching { VpnService.prepare(service) == null }.getOrDefault(false)
                when (Samopodem.reshit(hotel = hotel, vPerednemPlane = vPerednemPlane, vpnRazreshenie = vpnRazreshenie)) {
                    Samopodem.Shag.PODNYAT -> {
                        KLog.i(TAG, "человек службу не выключал — поднимаю ядро сам")
                        runCatching { Zapisi.perehod("samopodem", "служба поднята системой после смерти процесса", kto = "система") }
                        runCatching { AvtoVozvrat.ubratUvedomlenie(Application.application) }
                    }

                    Samopodem.Shag.UVEDOMIT -> {
                        KLog.w(TAG, "самоподъём невозможен (передний план: $vPerednemPlane, VPN разрешён: $vpnRazreshenie) — зову человека")
                        runCatching { AvtoVozvrat.pokazatUvedomlenie(Application.application, AvtoVozvrat.Povod.UBITA) }
                        pogasitTikho("самоподъём невозможен")
                        return@launch
                    }

                    Samopodem.Shag.NICHEGO -> {
                        KLog.i(TAG, "человек службу выключал — липкий перезапуск гашу")
                        pogasitTikho("человек службу выключал")
                        return@launch
                    }
                }
            }
            Settings.startedByUser = true
            try {
                startCommandServer()
            } catch (e: Exception) {
                stopAndAlert(Alert.StartCommandServer, e.message)
                return@launch
            }
            startService()
        }
        // Липкая: убили процесс — система поднимет службу сама и позовёт сюда без интента.
        // Штатная остановка (stopSelf) липкость снимает, так что выключенная человеком
        // служба не возвращается.
        return Service.START_STICKY
    }

    /** Погасить службу, которой не следовало подниматься: без ядра, без аварии и без возврата. */
    private suspend fun pogasitTikho(pochemu: String) {
        serviceStopping = true
        zhiva = false
        ProbeSocket.useProtector(null)
        withContext(Dispatchers.Main) {
            if (receiverRegistered) {
                service.unregisterReceiver(receiver)
                receiverRegistered = false
            }
            notification.close()
            status.value = Status.Stopped
            Pult.sluzhbaOstanovlena()
            KLog.i(TAG, "служба погашена тихо: $pochemu")
            service.stopSelf()
        }
    }

    internal fun onBind(): IBinder = binder

    internal fun onDestroy() {
        if (status.value == Status.Stopped && !zhiva) {
            // Штатно: служба остановлена нами или была только привязана (плитка, экран) и не
            // запускалась. Раньше и это писалось как «сервис уничтожен системой» и путало
            // разбор: казалось, что система раз за разом убивает работающую службу.
            KLog.i(TAG, "служба уничтожена штатно (остановлена или была только привязана)")
        } else {
            // Сюда приходят без нашей остановки: человек ничего не нажимал, а службы нет.
            KLog.w(TAG, "сервис уничтожен системой без команды остановки (статус ${status.value})")
            zhiva = false
            // Службы нет, процесс жив: его дальнейшая смерть — уже не смерть со службой. Иначе
            // флаг оставался на диске, и следующее убийство пустого процесса шло испытанию
            // пульта падением. Самоподъём ниже поднимет флаг заново.
            Pult.sluzhbaOstanovlena()
            AvtoVozvrat.posleGibeli()
        }
        binder.close()
    }

    @OptIn(DelicateCoroutinesApi::class)
    internal fun onRevoke() {
        // Разрешение на VPN отобрали снаружи (другое VPN-приложение, политика, человек в
        // системных настройках). Со стороны это «оно само выключилось» — раньше здесь
        // просто гасло, и человеку не было видно ни строки. 28.10.2026: отзывы шли в
        // первую минуту после включения экрана — похоже на другое VPN-приложение, а не
        // на человека в настройках, поэтому пробуем вернуться сами, но только один раз:
        // спорить с чужим захватом разрешения циклом перезапуска — не наше дело.
        KLog.w(TAG, "система отозвала разрешение на VPN — останавливаюсь")
        // Отметку кладём в настройки, чтобы она уехала на сервер в паспорте устройства
        // (см. Kelevra.deviceHeaders). Разбор 10.09.2026: туннель гасила сама
        // система, и узнать это можно было только вручную внутри архива журнала.
        runCatching { Settings.vpnRazreshenieOtozvanoV = System.currentTimeMillis() }
        runCatching { Zapisi.perehod("vpn_otozvan", "система отозвала разрешение на VPN", kto = "система") }
        // stopService ниже сам стирает startedByUser — запоминаем, включал ли человек, до него.
        val vklyuchal = Settings.startedByUser
        stopService("система: разрешение на VPN отозвано")
        GlobalScope.launch(Dispatchers.IO) {
            // Ждём, пока остановка дойдёт до конца: иначе возврат увидит ещё живую службу
            // и решит, что поднимать нечего, а запуск поверх останова его же и погасит.
            var zhdali = 0L
            while (zhiva && zhdali < 10_000L) { delay(200); zhdali += 200 }
            delay(1_000)
            // Один тихий перезапуск, если право на VPN на месте (VpnService.prepare()
            // уже вернул null — значит права не отнимали, просто кто-то временно
            // перехватил туннель). Прав нет — AvtoVozvrat сразу зовёт человека
            // уведомлением «нажмите, чтобы включить», без попытки подняться.
            AvtoVozvrat.vernut(AvtoVozvrat.Povod.OTOZVANO, maxPopytok = 1, hotelBylo = vklyuchal)
        }
    }

    internal fun sendNotification(notification: Notification) {
        val builder =
            NotificationCompat.Builder(service, notification.identifier).setShowWhen(false)
                .setContentTitle(notification.title).setContentText(notification.body)
                .setOnlyAlertOnce(true).setSmallIcon(R.drawable.ic_stat_kelevra)
                .setColor(ContextCompat.getColor(service, R.color.k_accent))
                .setCategory(NotificationCompat.CATEGORY_EVENT)
                .setPriority(NotificationCompat.PRIORITY_HIGH).setAutoCancel(true)
        if (!notification.subtitle.isNullOrBlank()) {
            builder.setContentInfo(notification.subtitle)
        }
        if (!notification.openURL.isNullOrBlank()) {
            builder.setContentIntent(
                PendingIntent.getActivity(
                    service,
                    0,
                    Intent(
                        service,
                        MainActivity::class.java,
                    ).apply {
                        setAction(Action.OPEN_URL).setData(Uri.parse(notification.openURL))
                        setFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    },
                    ServiceNotification.flags,
                ),
            )
        }
        GlobalScope.launch(Dispatchers.Main) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Application.notification.createNotificationChannel(
                    NotificationChannel(
                        notification.identifier,
                        notification.typeName,
                        NotificationManager.IMPORTANCE_HIGH,
                    ),
                )
            }
            Application.notification.notify(notification.typeID, builder.build())
        }
    }

    // libbox из ядра v1.14.1 добавил в платформенный интерфейс парный метод к
    // sendNotification: ядро само просит снять уже показанное уведомление.
    // Публикуем мы его через notify(typeID) — значит и снимать надо по typeID.
    internal fun cancelNotification(identifier: String, typeID: Int) {
        GlobalScope.launch(Dispatchers.Main) {
            Application.notification.cancel(typeID)
        }
    }

    override fun triggerNativeCrash() {
        Thread {
            Thread.sleep(200)
            throw RuntimeException("debug native crash")
        }.start()
    }

    /**
     * Собственный лог ядра sing-box.
     *
     * Целиком он идёт на уровне debug — это поток, и держать его выше значит утопить
     * журнал. Но паника и ошибки ядра — это ровно та авария, ради которой журнал и
     * заведён, и терять их в общем потоке нельзя. Поэтому строки, в которых ядро
     * ругается, повторяются предупреждением: их видно даже беглым взглядом.
     */
    override fun writeDebugMessage(message: String?) {
        val text = message ?: return
        KLog.d("sing-box", text)
        if (LOUD_CORE_WORDS.any { text.contains(it, ignoreCase = true) }) {
            KLog.w(TAG, "ядро: ${text.take(500)}")
        }
    }

    override fun connectSSHAgent(): Int = -1
}
