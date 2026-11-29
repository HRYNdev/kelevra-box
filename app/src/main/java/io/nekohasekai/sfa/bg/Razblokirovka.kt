package io.nekohasekai.sfa.bg

import android.content.Context
import android.os.Build
import android.os.UserManager
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Разблокирован ли пользователь: до первого ввода PIN (после перезагрузки) шифрованное
 * хранилище (CE) недоступно — ни база Room с настройками, ни `filesDir`, ни внешний каталог.
 * Процесс при этом может подняться: плитка быстрых настроек объявлена `directBootAware`.
 */
object Razblokirovka {
    fun da(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return true
        return runCatching {
            (context.getSystemService(Context.USER_SERVICE) as UserManager).isUserUnlocked
        }.getOrDefault(true)
    }
}

/**
 * Дело, которое можно делать только после разблокировки, и ровно один раз на процесс.
 * [poprobovat] звут из каждого места, где разблокировку можно заметить (событие
 * `ACTION_USER_UNLOCKED`, `BOOT_COMPLETED`, сам старт процесса): до разблокировки оно
 * ничего не трогает и возвращает false, после — запускает [delo] один раз.
 */
class RazovyyZapusk(
    private val razblokirovano: () -> Boolean,
    private val delo: () -> Unit,
) {
    private val zapushcheno = AtomicBoolean(false)

    fun poprobovat(): Boolean {
        if (!razblokirovano()) return false
        if (zapushcheno.compareAndSet(false, true)) delo()
        return true
    }
}
