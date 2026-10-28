package com.xiaohypercleaner.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.Rect
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import android.view.WindowManager
import android.view.accessibility.AccessibilityWindowInfo
import android.view.accessibility.AccessibilityNodeInfo
import com.xiaohypercleaner.R
import com.xiaohypercleaner.XiaoHyperApp
import com.xiaohypercleaner.data.ActivityScanner
import com.xiaohypercleaner.data.AdaptiveCatalog
import com.xiaohypercleaner.data.ComponentVerifier
import com.xiaohypercleaner.data.ConsentWallHandler
import com.xiaohypercleaner.data.DirectIntentNavigator
import com.xiaohypercleaner.data.PreferencesManager
import com.xiaohypercleaner.data.RomProfile
import com.xiaohypercleaner.data.ScanOrchestrator
import com.xiaohypercleaner.data.SemanticCatalog
import com.xiaohypercleaner.data.SemanticGate
import com.xiaohypercleaner.data.SimplePlan
import com.xiaohypercleaner.data.SimpleSteps
import com.xiaohypercleaner.data.SwitchFinder
import com.xiaohypercleaner.util.AppLog
import com.xiaohypercleaner.util.NodeTree
import com.xiaohypercleaner.util.TextMatcher
import com.xiaohypercleaner.util.DiagnosticSnapshotManager
import com.xiaohypercleaner.util.StepDiagnostics
import com.xiaohypercleaner.util.StepMetrics
import com.xiaohypercleaner.util.UiWait
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Автоматизация шагов Простого режима через Accessibility: запуск приложения, drill-навигация,
 * поиск тумблеров, откат. Таймауты адаптивные, тексты и пути — из каталога.
 */
class SimpleRunner(private val service: AdbEnablerService) {

    companion object {
        private const val TAG = "SimpleRunner"

        /**
         * Маркер снапшот-ключа дополнительной цели: `<stepId>#extra:<подпись строки>`.
         * Главный тумблер хранится под своим `stepId`; откат разбирает ключи по этому
         * маркеру и ищет строку ПО ПОДПИСИ (индекса в каталоге у строки нет).
         */
        internal const val EXTRA_KEY_MARKER = "#extra:"

        // ═══════════════════════════════════════════════════════════════
        // Адаптивные таймауты
        // ═══════════════════════════════════════════════════════════════
        private const val BASE_TIMEOUT_MS = 16_000L
        private const val LONG_PATH_TIMEOUT_MS = 22_000L
        private const val VERY_LONG_PATH_TIMEOUT_MS = 26_000L
        private const val APP_TIMEOUT_MS = 20_000L
        private const val APP_LONG_PATH_TIMEOUT_MS = 26_000L
        private const val APP_VERY_LONG_PATH_TIMEOUT_MS = 32_000L
        /** Цена одного пункта маршрута (действие + подтверждение) в бюджете шага. */
        private const val ROUTE_ITEM_BUDGET_MS = 2_000L

        /** Надбавка к бюджету за прогрев внешнего экрана (Лента виджетов): без неё повтор не влезает в бюджет. */
        private const val WARMUP_BUDGET_MS = 8_000L

        /** Ожидание появления Ленты виджетов после свайпа рабочего стола. */
        private const val WARMUP_FEED_WAIT_MS = 3_000L

        /** Потолок выдержки на догрузку карточек (значение каталога может быть меньше). */
        private const val WARMUP_SETTLE_MAX_MS = 4_000L

        /** Единственный реализованный способ прогрева: свайп рабочего стола к ленте. */
        private const val WARMUP_KIND_HOME_FEED_SWIPE = "home_feed_swipe"

        /**
         * resource-id-подстроки, по которым лента виджетов считается открытой (карточки
         * ленты приходят из `com.mi.android.globalminusscreen`, окно — лаунчера). Значения
         * каталога (`warmUp.confirmIds`) приоритетнее: они описывают экран варианта.
         */
        private val APP_VAULT_ID_HINTS = listOf("globalminusscreen")

        /**
         * После прогрева маршрут повторяется ОДИН раз, если экран подтверждён, а строки-цели нет:
         * карточки Ленты на свежем устройстве ещё не созданы (прогон rmv16fbxe).
         */
        private val WARMUP_REASONS = setOf("low_confidence", "switch_not_found")
        private const val HYPEROS_MULTIPLIER = 1.3f
        private const val MSA_TIMEOUT_MS = 40_000L
        private const val SECURITY_CLEANER_TIMEOUT_MS = 30_000L

        /**
         * Settings/GMS-маршруты не укладывались в базовые 16 с: тумблеры фактически выключались,
         * а шаг рапортовал timeout (прогон rmuh2vb1r, checked=false в снапшотах).
         */
        private const val SETTINGS_LONG_TIMEOUT_MS = 30_000L

        private val SPECIAL_TIMEOUTS = mapOf(
            "msa" to MSA_TIMEOUT_MS,
            "security_sys" to SECURITY_CLEANER_TIMEOUT_MS,
            "cleaner" to SECURITY_CLEANER_TIMEOUT_MS,
            // Карусель: пять тумблеров (главный + две строки подменю «Политика
            // конфиденциальности» + свайп + мобильные данные) и три перехода между
            // экранами — базового бюджета не хватало (прогон rmuoh815k).
            "carousel" to 30_000L,
            // Перебор кандидатов-папок и активностей установщика: шаги дольше базовых.
            "folder_recommendations" to 34_000L,
            "installer_recommendations" to 26_000L,
            // Mi Music: три уровня drill (☰ → «Настройки» → «Расширенные настройки»), целевые
            // тумблеры лежат в разделе ниже сгиба — к бюджету добавляются прокрутки (rmuef7nbf).
            "music_sys" to 26_000L,
            // Settings/GMS-шаги: тот же бюджет, что у security_sys — успевают дойти до
            // тумблера и подтвердить его состояние.
            "sys_recommendations" to SETTINGS_LONG_TIMEOUT_MS,
            "ads_personalization" to SETTINGS_LONG_TIMEOUT_MS,
            "ux_program" to SETTINGS_LONG_TIMEOUT_MS,
            "google_diagnostics" to SETTINGS_LONG_TIMEOUT_MS,
            "home_suggestions" to SETTINGS_LONG_TIMEOUT_MS,
            "themes" to SETTINGS_LONG_TIMEOUT_MS,
            "mivideo" to SETTINGS_LONG_TIMEOUT_MS,
            "browser_sys" to SETTINGS_LONG_TIMEOUT_MS,
            "carousel" to SETTINGS_LONG_TIMEOUT_MS
        )

        // ═══════════════════════════════════════════════════════════════
        // Возобновляемые шаги (не требуют сброса настроек)
        // ═══════════════════════════════════════════════════════════════
        private val SETTINGS_RESUMABLE_STEPS = setOf(
            "msa", "sys_recommendations", "ads_personalization", "ux_program",
            "google_diagnostics", "carousel"
        )

        // ═══════════════════════════════════════════════════════════════
        // Системные диалоги
        // ═══════════════════════════════════════════════════════════════
        // MEDIA-разрешения (музыка, видео) обрабатывает ConsentWallHandler.

        // ═══════════════════════════════════════════════════════════════
        // Структурный поиск ⋮/⚙
        // ═══════════════════════════════════════════════════════════════
        /**
         * Кнопки-меню в шапке экрана. Отдельный список: в списках элементов встречается
         * «Больше меню» (Музыка: `item_menu` у каждого трека) — общий overflow-поиск
         * цеплял строку списка, тапал не туда, и меню шапки не открывалось
         * (прогон rmua2sd7x: music_sys drill_failed на уровне 1).
         */
        private val HEADER_MENU_TEXTS = listOf(
            "Показать меню", "Show menu", "Открыть меню", "Меню", "Menu"
        )

        private val OVERFLOW_TEXTS = listOf(
            "⋮", "Ещё", "Еще", "Больше", "Меню",
            "⚙", "⚙️", "Настройки", "Настройка",
            "More", "More options", "Menu", "Settings",
            "Больше опций", "Дополнительно", "Дополнительные настройки"
        )

        /**
         * Подписи «выход/удаление»: такие узлы drill-поиском не выбираются НИКОГДА.
         *
         * Прогон rmvimewq4 (music_sys): стена согласия без живой кнопки, уровень «Показать
         * меню» не подтвердился, поиск ушёл в позиционный fallback и тапнул `tv_quit`
         * («Выход») — приложение закрылось, шаг бурил системные Настройки и упал
         * `markers_mismatch`. Тот же класс guard-ов, что «install-тексты не тапаются
         * никогда» у ловца установщика.
         */
        private val EXIT_TEXTS = listOf(
            "Выход", "Выйти", "Выход из аккаунта", "Закрыть приложение", "Удалить", "Сбросить",
            "Отписаться", "Exit", "Quit", "Close app", "Sign out", "Log out",
            "Delete", "Remove", "Reset"
        )

        private val OVERFLOW_GESTURE_POINTS = listOf(
            Pair(0.96f, 0.06f), Pair(0.90f, 0.06f),
            Pair(0.96f, 0.12f), Pair(0.90f, 0.12f)
        )

        /** Уровни-меню drill: открываются overflow-поиском (текст или contentDescription). */
        private val MENU_LEVEL_TEXTS = setOf(
            "⋮", "", "⚙️", "Ещё", "Еще", "Больше", "Дополнительно", "More", "Más", "Menu"
        )

        /** Пакет системных настроек (проверка foreground для системных шагов). */
        private const val SETTINGS_PACKAGE = "com.android.settings"
        /** Предельная глубина обхода превью папки лаунчера (icon_container → preview → itemN). */
        private const val FOLDER_PREVIEW_DEPTH = 3

        /** Долгий тап: контекстное меню папки (HyperOS 2/3 → «Изменить папку»). */
        private const val LONG_PRESS_MS = 800L

        /**
         * Кнопки, которых НЕ должно быть на экране, когда «тумблер исчез из дерева» объявляется
         * успехом: диалог перекрывает экран, и исчезновение узла — это перекрытие, а не применённая
         * настройка (прогон rmuslthv7). Список узкий намеренно: без «ОК»/«Отключить», которые
         * бывают и обычными строками настроек.
         */
        private val DIALOG_ACTION_TEXTS =
            listOf("Нет, спасибо", "Отмена", "Cancel", "Отклонить")

        /** Негативные кнопки для закрытия оставшегося диалога шага (при провале). */
        private val DIALOG_NEGATIVE_TEXTS =
            listOf("Отмена", "Cancel", "Нет, спасибо", "No", "Отклонить", "Закрыть", "Close")

        /** Пауза после открытия папки: поповер анимируется. */
        private const val FOLDER_OPEN_DELAY_MS = 500L

        /** Ожидание поповера папки после тапа (анимация MIUI до ~0,5 с). */
        private const val FOLDER_POPOVER_WAIT_MS = 2_000L
        private const val FOLDER_POPOVER_POLL_MS = 200L
        /** Сколько раз пробуем нажать название папки в поповере. */
        private const val FOLDER_TITLE_TAPS = 2
        /** Глубина подъёма по предкам при проверке «узел принадлежит иконке рабочего стола». */
        private const val ICON_ANCESTOR_DEPTH = 6

        /** Сколько активностей установщика пробуем, прежде чем признать шаг неприменимым. */
        private const val MAX_INSTALLER_CANDIDATES = 5

        /**
         * Сколько папок рабочего стола проверяем за шаг. Папка с рекомендациями может быть
         * не первой по дереву (POCO: первой стоит «Инструменты»), поэтому проверяются ВСЕ папки.
         */
        private const val MAX_FOLDER_PROBES = 12

        /**
         * Сколько папок проверяем структурно, если НИ ОДНО имя не совпало с подсказками
         * каталога: у пользователя бывает 20 папок, и перебор всех — недопустимо дорогой
         * путь. Не нашли среди них — честное «не найдено автоматически».
         */
        private const val MAX_FOLDER_STRUCTURAL_PROBES = 4

        /**
         * Сколько страниц рабочего стола просматриваем в поиске папок: папка может стоять
         * не на активной странице. После обхода возвращаемся на исходную страницу (C4/R2-5).
         */
        private const val HOME_PAGE_SWEEP_MAX = 4

        /**
         * Запасной нижний отступ перед тапом тумблера (жест-зона навбара): основной путь —
         * фактическая высота навбара ([bottomTapMarginPx]), фиксированные пиксели врут на другом DPI.
         */
        private const val WINDOW_TAP_BOTTOM_MARGIN_DP = 32

        /** Нижняя граница отступа: меньше — тап возвращается в жест-зону навбара. */
        private const val WINDOW_TAP_BOTTOM_MARGIN_MIN_DP = 16

        /** Верхняя граница — пятая часть окна: больше зациклило бы прокрутку к строке. */
        private const val WINDOW_TAP_BOTTOM_MARGIN_MAX_FRACTION = 5

        /** Жест и пауза перелистывания страницы рабочего стола. */
        private const val HOME_PAGE_SWIPE_MS = 260L
        private const val HOME_PAGE_SWIPE_SETTLE_MS = 350L

        /** Резерв бюджета шага: ниже него новые папки не пробуем. */
        private const val FOLDER_BUDGET_RESERVE_MS = 4_000L

        /** Пакеты-лаунчеры MIUI: папки рабочего стола есть только в них. */
        private val LAUNCHER_PACKAGES = listOf(
            "com.miui.home", "com.mi.android.globallauncher", "com.miui.launcher", "com.mi.global.home"
        )

        /**
         * Системные поверхности, законно перекрывающие экран шага: диалоги разрешений и панель
         * systemui. Guard чужого окна (P4) считает их своими — иначе шаг останавливался бы на
         * системном диалоге.
         */
        private val SYSTEM_SURFACE_PACKAGES = listOf(
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.lbe.security.miui",
            "com.android.systemui"
        )

        /** Причина остановки навигации на чужом окне: дрил не тапает чужое приложение (P4). */
        internal const val FOREIGN_WINDOW = "foreign_window"

    /**
     * Токен отмены шага: отмена — не провал, поэтому причина не рапортуется ни в `onResult`,
     * ни в `onSkipped` (иначе явные `Result(false, REASON_CANCELLED)` из drill/папок попадали
     * бы в failed отчёта). Один владелец токена — и у производителя, и у потребителя.
     */
    internal const val REASON_CANCELLED = "cancelled"

        /** Префикс шагов управления уведомлениями приложений. */
        private const val NOTIF_PREFIX = "notif_"

        /** Признаки активности настроек установщика (активности установки не входят). */
        private val INSTALLER_SETTINGS_KEYWORDS =
            listOf("settings", "preference", "recommend", "advanced", "scan")

        /** Тексты подтверждения установки: по ним не тапаем никогда. */
        private val INSTALL_CONFIRM_TEXTS =
            listOf("установить", "установка", "install", "安装", "instalar", "instalir")

        /** msa: максимум ожидания включённой кнопки отзыва, поллинг и пауза на сам отзыв. */
        private const val MSA_REVOKE_WAIT_MAX_MS = 12_000L
        private const val MSA_CONFIRM_POLL_MS = 250L

        /**
         * Окно ПОЯВЛЕНИЯ диалога отзыва после тапа по чекбоксу msa. У диалога свой
         * отсчёт MIUI (~10 с до активации «Отозвать»), поэтому ограничивается именно
         * появление диалога: если признаков диалога нет, дальше ждать нечего —
         * проверяем фактическое состояние тумблера и выходим.
         */
        private const val MSA_DIALOG_APPEAR_WAIT_MS = 2_000L

        /** Повтор тапа по отсчётной кнопке: не чаще одного в это окно, всего ≤3. */
        private const val MSA_TAP_RETRY_MIN_MS = 500L
        private const val MSA_TAP_MAX = 3

        /**
         * Запас к окну отсчёта: подпись показывает «(9 с)», а кнопка становится кликабельной
         * позже конца отсчёта (исторически ~10,4 с, прогон rmuvlyyor). Прогон rmve63243:
         * `window=9250ms taps=0 progress=true` — окно кончилось раньше активации, шаг упал
         * `revoke_not_confirmed`, не сделав ни одного тапа. Ранний выход по кликабельной кнопке
         * остаётся, поэтому запас удлиняет только неуспешный путь.
         */
        private const val MSA_ACTIVATION_MARGIN_MS = 3_000L

        /**
         * Повтор тапа в фазе settle: не раньше этого времени с последнего тапа И только если
         * кнопка снова кликабельна. Прежний повтор срабатывал через 140 мс по только что
         * нажатой кнопке и отсчёт перезапускался (прогон rmvcp6zzq: `revoke tapped` 41.897 →
         * повтор 42.038).
         */
        private const val MSA_SETTLE_RETRY_MIN_MS = 2_000L

        /** Токен дампа: диалог отзыва ещё на экране в момент провала (снимается ДО BACK). */
        private const val REASON_REVOKE_DIALOG_OPEN = "revoke_dialog_open"

        /**
         * Токены одноразовых дампов A3 (один снимок на случай за прогон): ожидаемый диалог
         * не появился ни в своём окне, ни после координатного повтора ([REASON_DIALOG_MISSING]),
         * либо тап по тумблеру не дал наблюдаемого эффекта ([REASON_TAP_NO_EFFECT]).
         */
        private const val REASON_DIALOG_MISSING = "dialog_missing"
        private const val REASON_TAP_NO_EFFECT = "tap_no_effect"

        /**
         * A.2: опросы стен исчерпаны, а маркеры стены на экране видны — случай «стена есть,
         * но её больше не опрашивают». Снимок отвечает на вопрос, что это была за стена.
         */
        private const val REASON_WALL_SKIPPED_WITH_MARKERS = "wall_skipped_with_markers"

        /**
         * Гейт тапа: сколько чтений bounds ПОДРЯД считается стабильностью, потолок ожидания
         * стабильности и шаг опроса. Бюджет шага эти окна не увеличивают.
         */
        internal const val TAP_STABLE_READS = 2
        private const val TAP_STABLE_MAX_MS = 600L
        private const val TAP_STABLE_POLL_MS = 100L

        /** Отсчётный хвост кнопки MIUI: «(9 с)», «(9s)», «(9)» — кнопка ещё неактивна. */
        private val COUNTDOWN_LABEL_REGEX = Regex("\\(\\s*\\d+\\s*(с|s)?\\s*\\)")
        /** Потолок ожидания отзыва после подтверждения: завершать шаг с открытым диалогом нельзя — он уносит следующий (прогон rmuslthv7). */
        private const val MSA_REVOKE_SETTLE_MAX_MS = 7_000L

        /**
         * Потолок ожидания ЗАКРЫТИЯ диалога прогресса после тапа. Отзыв на MIUI идёт до ~7 с
         * (прогон rmv5fd8wl: `revoke_settle elapsed=7202ms`), поэтому 7 с доказанно мало;
         * 10 с — верхняя граница, сверху режется остатком бюджета над резервом.
         */
        private const val MSA_PROGRESS_CLOSE_MAX_MS = 10_000L

        /** Причина: диалог прогресса отзыва не закрылся за окно settle (честный таймаут). */
        private const val REASON_PROGRESS_DIALOG_TIMEOUT = "progress_dialog_timeout"

        /** Токен вердикта: диалог ушёл, строка исчезла, состояние не читалось — «не подтверждено». */
        internal const val REASON_STATE_UNREADABLE = "state_unreadable"

        /** Токен: корень окна недоступен или дерево пустое всю фазу — состояние НЕИЗВЕСТНО. */
        private const val REASON_NO_ROOT_WINDOW = "no_root_window"

        /** Токен: бюджет срезал окно ожидания до нуля — ожидания и повтора не было вовсе. */
        private const val REASON_SETTLE_WINDOW_ZERO = "settle_window_zero"

        /** Диагностическая фаза: второй заход ожидания после повторного тапа. */
        private const val WAIT_REVOKE_SETTLE_RETRY = "revoke_settle_retry"

        /** Обычный провал подтверждения отзыва. */
        private const val REASON_REVOKE_NOT_CONFIRMED = "revoke_not_confirmed"

        /** В откате не подтвердилась повторная авторизация msa (стена согласия). */
        internal const val REASON_CONSENT_NOT_CONFIRMED = "consent_not_confirmed"

        /** Попытки принять стену согласия при возврате msa (инвариант welcome-стен: не больше 3). */
        private const val REVERSE_CONSENT_ATTEMPTS = 3

        /** Пауза между попытками: MIUI рисует стену согласия уже после тапа по тумблеру. */
        private const val REVERSE_CONSENT_SETTLE_MS = 1_200L

        /** Финальное ожидание целевого состояния тумблера после принятия стены. */
        private const val REVERSE_CONSENT_STATE_WAIT_MS = 1_500L

        /** Фолбэк-действие варианта: очистка данных + отклонение приветствия. */
        private const val FALLBACK_ACTION_CLEAR_DATA = "clear_data_decline"

        /** Точка входа варианта: маршрут через Настройки, а не через приложение. */
        private const val ENTRY_SETTINGS = "settings"

        /** Причины, при которых применяется фолбэк-действие варианта. */
        private val FALLBACK_REASONS =
            setOf("drill_failed", "switch_not_found", "low_confidence", "verify_failed")

        // ═══════════════════════════════════════════════════════════════
        // Общие константы
        // ═══════════════════════════════════════════════════════════════
        // Паузы после навигации сокращены, ожидания — опросные с ранним выходом, поэтому и растут сами.
        private const val UI_SETTLE_DELAY_MS = 450L
        /** Пауза после снятия отметки с чекбокса персонализации (до проверки факта). */
        private const val UNCHECK_SETTLE_DELAY_MS = 250L
        private const val APP_LAUNCH_DELAY_MS = 1200L
        private const val CONTENT_WAIT_MS = 1600L

        /**
         * Готовность приложения после запуска: холодный старт MIUI-приложений (WebView-магазин) не
         * укладывается в фиксированные 2 с — раннер сжигал бюджет и стартовал бурение на сплэше (rmu8qhjhi).
         */
        private const val APP_READY_WAIT_MS = 3_000L

        /** Готовность экрана приложения перед бурением: подписи первого уровня маршрута. */
        private const val APP_SCREEN_WAIT_MS = 3_000L
        /** Пакет шага уже на переднем плане: уровень входа ждём коротким окном. */
        private const val APP_SCREEN_WAIT_FOREGROUND_MS = 2_000L
        private const val APP_READY_POLL_MS = 250L

        /** Потолок ожидания перехода drill-уровня (тексты уровня ЛИБО смена экрана). */
        private const val DRILL_LANDED_WAIT_MS = 2_000L

        /** Settle после прокрутки: опрос сдвига экрана, 400 мс — верхний лимит. */
        private const val SCROLL_SETTLE_WAIT_MS = 400L
        /** Повторное чтение состояния тумблера: MIUI применяет его с задержкой. */
        private const val SWITCH_VERIFY_ATTEMPTS = 3
        private const val SWITCH_VERIFY_RETRY_DELAY_MS = 250L
        /** Ожидание кнопки-отказа после главного тумблера (Карусель: «Нет, спасибо»). */
        private const val TOGGLE_DECLINE_WAIT_MS = 1500L

        // ─── Единый механизм ожиданий (waitFor) ───────────────────────────
        // Интервалы опроса 150..250 мс: ожидания стали опросными с ранним выходом,
        // фиксированные паузы после успешного действия убраны.
        private const val WAIT_POLL_MS = 200L
        private const val WAIT_POLL_FAST_MS = 150L
        private const val WAIT_POLL_SLOW_MS = 250L
        /** Сколько чтений ПОДРЯД подтверждают важное состояние (отзыв msa, исчезнувшая строка). */
        private const val WAIT_CONFIRM_READS = 2

        /** Ожидание готовности рабочего стола после HOME (опрос, а не фиксированные 500 мс). */
        private const val HOME_SETTLE_WAIT_MS = 500L

        /** Словарь причин ожиданий: попадает в StepDiag как `event=WAIT reason=…`. */
        private const val WAIT_DIALOG_APPEAR = "dialog_appear"
        private const val WAIT_ROUTE_CONFIRM = "route_confirm"
        private const val WAIT_VERIFY_STATE = "verify_state"
        private const val WAIT_APP_ENTRY = "app_entry"
        private const val WAIT_DECLINE_DIALOG = "decline_dialog"
        private const val WAIT_REVOKE_SETTLE = "revoke_settle"
        private const val WAIT_UI_SETTLE = "ui_settle"
        private const val WAIT_FEED_APPEAR = "feed_appear"

        /** Ожидание исчезновения экрана-опроса после BACK/отправки (WebView-переход). */
        private const val FEEDBACK_SURVEY_WAIT_MS = 3_000L
        private const val FEEDBACK_SURVEY_POLL_MS = 250L
        private const val CONFIRM_RETRY_MS = 700L
        /**
         * Окно ПОЯВЛЕНИЯ кнопки подтверждения после тапа: диалог MIUI отрисовывается за ~0.7 с,
         * поэтому лимит [SimpleSteps.Step.confirmWaitMs] усекается этим окном (выход — по найденной кнопке).
         */
        private const val CONFIRM_APPEAR_WAIT_MS = 1_500L
        /** Финальная проверка «диалог не остался открытым» после подтверждённого состояния. */
        private const val CONFIRM_QUICK_WAIT_MS = 500L

        /**
         * Попыток подтверждения диалога: основная + один повтор. Дальше — честный провал
         * шага (`confirm_not_closed`): подтверждение, которое не нажалось, оставляет диалог
         * открытым и ломает следующий шаг (прогон rmulhb4yq, downloads).
         */
        private const val CONFIRM_ATTEMPTS = 2
        private const val SWITCH_FALLBACK_SCROLLS = 4

        /**
         * Шаг неприменим на этом устройстве: экрана/строк шага здесь нет вовсе.
         * Отдельный исход (skip), а не FAIL — иначе отчёт врёт (POCO Launcher).
         */
        internal const val NOT_APPLICABLE = "not_applicable"

    /**
     * Экран маршрута не подтвердился после intent-шага и одного relaunch (D1, браузер):
     * честный skip в ведре UNRESOLVED — тумблер на чужом экране не ищем.
     */
    internal const val ROUTE_SCREEN_UNCONFIRMED = "route_screen_unconfirmed"

        /**
         * Настройка лаунчера, которой на прошивке нет вовсе (POCO: в настройках
         * рабочего стола нет ни «Показывать предложения», ни рекомендаций).
         */
        internal const val LAUNCHER_ABSENT = "launcher_setting_absent"

        /**
         * Поповер папки открылся, но её редактор/секция рекомендаций не открылись ни
         * тапом по названию, ни контекстным меню: это промах автоматизации, а не
         * «нет на устройстве» (ведро UNRESOLVED в отчёте).
         */
        internal const val FOLDER_EDITOR_NOT_OPENED = "folder_editor_not_opened"

        /**
         * Папки проверены все, секции рекомендаций нет ни в одной — и хотя бы одна папка была
         * подтверждена СИЛЬНО (в форварде: редактор открылся, тумблера нет).
         */
        internal const val FOLDER_SWITCH_ABSENT = "folder_switch_absent"

        /**
         * Откат: папка подтверждена сильно, а строки-цели в ней нет. Это НЕ «настройки на
         * устройстве нет»: шаг восстанавливается из снапшота, значит строку мы видели и
         * тумбили (в прогоне rmvb6atul та же папка «Russia» в прямой фазе тумблернулась).
         * Причина уходит в ведро «не нашёл» (`else` в classifySkip) и в отчёте отката
         * считается провалом восстановления.
         */
        internal const val FOLDER_SECTION_VANISHED = "folder_section_vanished"

        /**
         * Тумблер выключен самой прошивкой (`enabled=false` у строки и её
         * кликабельного предка): настройки на устройстве нет — ведро «нет на
         * устройстве», а не промах (Ленты виджетов «Показывать уведомления»,
         * дамп `appvault_notif_disabled`).
         */
        internal const val SWITCH_DISABLED_BY_ROM = "switch_disabled"

    /** Откат: повторный вход не привёл drill-шаг на его экран — бурить чужой экран нельзя. */
    internal const val REVERSE_SCREEN_NOT_REACHED = "screen_not_reached"

        /** У установщика нет экспортированных активностей настроек на этой прошивке. */
        internal const val INSTALLER_SETTINGS_ABSENT = "installer_settings_not_found"

        /** Все кандидаты настроек установщика отказали в старте (Permission Denial). */
        internal const val INSTALLER_SETTINGS_DENIED = "installer_settings_denied"

        /**
         * Исход обхода папок. В форварде «секции рекомендаций нет» ([FOLDER_SWITCH_ABSENT]) — только
         * когда хотя бы одну папку довели до редактора с СИЛЬНЫМ подтверждением
         * ([FolderEditorEvidence.STRONG]); иначе это промах автоматизации ([FOLDER_EDITOR_NOT_OPENED]).
         * Конъюнкция с [foldersChecked] документирует инвариант: сильное подтверждение возможно только
         * внутри засчитанной папки (счётчик растёт до вызова `openFolderEditor`).
         *
         * В откате тот же признак означает ДРУГОЕ: строку видели и тумбили в этом же прогоне — значит
         * она исчезла ([FOLDER_SECTION_VANISHED]), а не «настройки на устройстве нет».
         */
        internal fun folderWalkReason(
            foldersChecked: Int,
            strongConfirmed: Int,
            reverse: Boolean
        ): String = when {
            foldersChecked <= 0 || strongConfirmed <= 0 -> FOLDER_EDITOR_NOT_OPENED
            reverse -> FOLDER_SECTION_VANISHED
            else -> FOLDER_SWITCH_ABSENT
        }

        /**
         * Ведро причины пропуска шага (статический помощник: экземпляр раннера для этого не нужен).
         *
         * Маппинг reason → ведро (прогон rmumuqr53: навигационные провалы уезжали в «нет на
         * устройстве», и отчёт обвинял устройство вместо автоматизации):
         * - [SkipKind.LAUNCHER_ABSENT] — `launcher_setting_absent` (настройки рабочего стола, которой
         *   на прошивке нет);
         * - [SkipKind.NOT_ON_DEVICE] — ТОЛЬКО признаки отсутствия функции: `app_not_installed`,
         *   `folder_switch_absent`, `switch_disabled`, `installer_settings_not_found`,
         *   `installer_settings_denied`;
         * - [SkipKind.UNRESOLVED] — всё остальное: навигационные провалы (`not_applicable`,
         *   `drill_failed`, `screen_markers_absent`, `foreign_screen`, провалившийся route),
         *   `low_confidence`, `switch_not_found`, `verify_failed`, неизвестная причина и null.
         *
         * Канал прогона зовёт правило ради одного ведра: пропуском становится ТОЛЬКО
         * [SkipKind.NOT_ON_DEVICE]; LAUNCHER_ABSENT и UNRESOLVED размечены (их проверяет
         * SimpleRunnerApplicabilityTest), но провалы автоматизации считаются провалом (F6, rmvb6atul).
         */
        internal fun classifySkip(reason: String?): SkipKind = when (reason) {
            LAUNCHER_ABSENT -> SkipKind.LAUNCHER_ABSENT
            "app_not_installed", FOLDER_SWITCH_ABSENT, SWITCH_DISABLED_BY_ROM,
            INSTALLER_SETTINGS_ABSENT, INSTALLER_SETTINGS_DENIED -> SkipKind.NOT_ON_DEVICE
            else -> SkipKind.UNRESOLVED
        }

        /**
         * Кнопки установки/обновления/скачивания: тап по ним запрещён НАВСЕГДА.
         *
         * Инцидент 06.10.2026: координатный тап разведки по мастеру GetApps активировал
         * «СКАЧАТЬ(3077.1MB)» — магазин установил 11 приложений пачкой. Ни консент, ни
         * маршруты, ни тап по подписи не имеют права нажимать такие кнопки, поэтому
         * проверка стоит на всех путях выбора узла для тапа.
         */
        internal fun isInstallBlockedLabel(label: String?): Boolean {
            val normalized = TextMatcher.normalize(label)
            if (normalized.isEmpty()) return false
            return SemanticCatalog.installBlockedTextsAllLocales().any { blocked ->
                val candidate = TextMatcher.normalize(blocked)
                candidate.isNotEmpty() && normalized.contains(candidate)
            }
        }


        /** Поллинг проверки входного экрана (notif_*: подпись приложения). */
        private const val ENTRY_POLL_MS = 200L

        /** Variation selector эмодзи: «⚙» и «⚙️» — один и тот же уровень-меню. */
        private const val EMOJI_VARIATION_SELECTOR = "\uFE0F"

    /** Scroll-until-found для уровней drill: до 4 прокруток на уровень. */
    private const val DRILL_SCROLL_TRIES = 4

    /**
     * Scroll-until-found для строки-цели тумблера: строка живёт ниже сгиба
     * (Cleaner «Получать рекомендации» y≈2118 на экране 2400; App Vault
     * «Рекомендации приложений» за списком карточек), четырёх прокруток не хватало —
     * шаг уходил в low_confidence/keyword_mismatch (прогон rmulhb4yq).
     */
    private const val ROW_SCROLL_ATTEMPTS = 8

    /** Прокруток подряд без сдвига экрана, после которых «упёрлись» и прекращаем. */
    private const val ROW_SCROLL_STALL_LIMIT = 2

    /** Сколько совпавших узлов уровня пробуем, прежде чем признать уровень непройденным. */
    private const val DRILL_LEVEL_ATTEMPTS = 3

    /** Ожидание маркеров экрана после intent-шага маршрута (D1: браузер). */
    private const val ROUTE_SCREEN_WAIT_MS = 2_500L

    /** Ожидание маркеров после единственного relaunch (компонента → запасное действие). */
    private const val ROUTE_SCREEN_RETRY_WAIT_MS = 1_500L

    /** Поллинг подтверждения экрана маршрута. */
    private const val ROUTE_SCREEN_POLL_MS = 250L

    /** Ожидание повторного тапа маршрута: узел появляется после анимации списка. */
    private const val ROUTE_TAP_RETRY_WAIT_MS = 400L

    /** Ожидание готовности экрана входа маршрута по resource-id (`tab_container`). */
    private const val ROUTE_ENTRY_READY_WAIT_MS = 4_000L

    /** Повторы уровня drill после закрытия всплывшего диалога (permission целевого приложения). */
    private const val DRILL_CONSENT_RETRIES = 2
        private const val FRESH_DEVICE_DISMISS_LIMIT = 3

        /** Гейт оверлея: ожидание восстановления окна (Аддендум A4). */
        private const val OVERLAY_GATE_WAIT_MS = 2000L
        private const val OVERLAY_GATE_POLL_MS = 100L

        /**
         * Ожидание ПОДТВЕРЖДЕНИЯ passthrough-окна перед инъекцией жеста.
         * Запрос уходит в OverlayService через `startService` (асинхронно): жест,
         * отправленный сразу, попадает в ещё-перехватывающее окно — прогон rmumuqr53:
         * `tap: … via=node` → `touch intercepted x=972 y=2182` → пассивный канал
         * открылся на 60 мс позже, тап пропал, ретрай ударил по соседнему узлу.
         */
        private const val OVERLAY_PASSTHROUGH_WAIT_MS = 500L
        private const val OVERLAY_PASSTHROUGH_POLL_MS = 25L

        /** Повторы ТОГО ЖЕ узла уровня drill до перехода к следующему кандидату. */
        private const val DRILL_NODE_RETRIES = 2

        /**
         * Окно пропуска касаний оверлеем вокруг нашей инъекции (dispatchGesture):
         * покрывает settle сервиса, сам жест и обработку. Отсчёт идёт от постановки
         * запроса, поэтому берём с запасом (S4: ±500 мс вокруг жеста).
         */
        private const val OVERLAY_PASSTHROUGH_WINDOW_MS = 900L

        /**
         * Резерв бюджета шага на тап+verify тумблера: тапать «в последний момент»
         * бессмысленно — verify не успевает, шаг падает `timeout` без причины в логе.
         */
        private const val TOGGLE_BUDGET_RESERVE_MS = 4000L

        /**
         * Резерв бюджета на повторный вход drill-шага в откате: вход стоит до
         * [APP_SCREEN_WAIT_MS], а после него шагу нужны тумблер и verify
         * ([TOGGLE_BUDGET_RESERVE_MS]). Ниже этой границы повтор не начинаем — иначе
         * повтор съедал бы время, оставленное на само действие.
         */
        private const val REENTRY_RESERVE_MS = TOGGLE_BUDGET_RESERVE_MS + APP_SCREEN_WAIT_MS

        /** Потолок повторов входа на шаг: каждый повтор стоит до [APP_SCREEN_WAIT_MS]. */
        private const val MAX_REENTRY_ATTEMPTS = 3

        /** Сколько стен согласия принимаем в цикле обратного входа (страховка от вечной стены). */
        private const val MAX_REENTRY_WALLS = 2

    /** Пустых опросов стен на шаг: дальше обработчик не поднимается (экран без стены). */
    private const val MAX_WALL_MISSES_PER_STEP = 3

        /**
         * Стена согласия принимается ПЕРЕД повторным входом только в откате и не больше
         * [MAX_REENTRY_WALLS] раз на шаг: вечная стена не должна крутить цикл.
         */
        internal fun shouldHandleWallBeforeEntry(reverse: Boolean, wallsHandled: Int): Boolean =
            reverse && wallsHandled < MAX_REENTRY_WALLS

        /** Сколько ждать появления диалога подтверждения (confirmTexts) после тумблера. */
        /** Пауза после тапа подтверждения: проверяем, что диалог действительно закрылся. */
        private const val CONFIRM_SETTLE_MS = 400L

        private val SYSTEM_DIALOG_SKIPS = listOf(
            "Пропустить", "Пропустить настройку", "Не сейчас", "Закрыть", "Отозвать", "Отмена"
        )

        @Volatile
        var isRunning: Boolean = false; private set
        @Volatile
        var currentStepId: String? = null; private set
        @Volatile
        var lastFailureReason: String? = null; private set
    }

    data class Result(val success: Boolean, val reason: String? = null)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: kotlinx.coroutines.Job? = null

    @Volatile
    private var cancelled: Boolean = false

    /**
     * Последний провал уровня drill случился потому, что строки уровня НЕТ на экране
     * (в отличие от «нашли, но тап не дал эффекта»). Признак неприменимости app-шага.
     */
    // internal — для тестируемости (SimpleRunnerDrillTest).
    internal var lastDrillLevelNotFound: Boolean = false
    // lateinit: профиль устанавливается в run(). Прежний eager-detect был мёртвым:
    // результат перезаписывался в run() и никогда не читался, а на mock-сервисе
    // ронял конструктор (NPE на resources.configuration).
    private lateinit var romProfile: RomProfile

    // П.6: Флаг переиспользования окна настроек
    private var canResumeSettings: Boolean = false

    /** Дедлайн бюджета текущего шага: по нему считается остаток перед тумблером. */
    private var stepDeadlineMs: Long = 0L

    /**
     * Метрика шага (тапы и ожидания) для финальной DIAG-строки. Сбрасывается в начале шага —
     * числа второго шага не включают первый. Наблюдательный инструмент, на решения не влияет.
     */
    private val stepMetrics = StepMetrics()

    /** Снимок метрики для теста «метрики не текут между шагами». internal — для тестируемости. */
    internal fun metricsSnapshot(): StepMetrics.Snapshot = stepMetrics.snapshot()

    /**
     * Последнее ФАКТИЧЕСКИ прочитанное состояние тумблера главной строки текущего шага (null —
     * не читали). Строка исчезает из дерева после применения, и финальный readSwitchState даёт null,
     * хотя состояние читалось раньше (прогон rmuu1hsq6: VERDICT `checked_after=null`).
     * Сбрасывается на старте шага ([run]).
     */
    // internal — для тестируемости (SimpleRunnerVerifyTest).
    internal var lastReadSwitchState: Boolean? = null

    /**
     * Причина последнего вердикта отзыва msa: `revoke_not_confirmed` | `progress_dialog_timeout` |
     * `state_unreadable`. Вызывающий берёт её как причину результата: третий токен — это
     * «не подтверждено» (отдельное ведро отчёта), а не провал шага.
     */
    internal var lastRevokeReason: String = REASON_REVOKE_NOT_CONFIRMED

    /**
     * Фактическое состояние строки, прочитанное ПОСЛЕ тапа отзыва (null — не читалось ни разу).
     * Отдельно от [lastReadSwitchState], потому что тот пишет и дотаповое чтение: доказательством
     * пост-тапового состояния он быть не может. Сбрасывается в начале [confirmDelayedRevoke].
     */
    internal var revokeStateReadAfterTap: Boolean? = null

    /**
     * Пакеты, окна которых для drilling ТЕКУЩЕГО шага свои. Всё остальное — чужое окно, по нему
     * дрил не тапает и не скроллит (P4, прогон rmuyfjtvk: промо-ссылка Mi Music открыла Google Play,
     * и автоматизация продолжила тапать магазин).
     */
    private val entryPackages = HashSet<String>(4)

    /**
     * Шаг, для которого бюджет «возврат в приложение после ухода в чужое окно» уже
     * израсходован (P4). Один возврат на ШАГ, а не на попытку: в логе не должно быть
     * более одной строки `foreign_window_relaunch` на шаг, даже если шаг запущен повторно.
     * Бюджет обнуляется новым прогоном ([resetForeignRelaunchBudget]).
     */
    private var foreignRelaunchStepId: String? = null

    /**
     * Кандидаты повторного входа в приложение шага, зарезолвленные заранее (D3, прогон
     * rmvgvhbzu): незарезолвленный интент не запускается вовсе, иначе попытка сгорает на
     * `ActivityNotFoundException` ещё до ожидания экрана. Кэш — один слот на шаг,
     * сбрасывается на входе в шаг.
     */
    private var entryCandidatesStepId: String? = null
    private var entryCandidatesCache: List<Intent> = emptyList()

    /** Новый прогон — новый бюджет возврата в приложение шага. */
    internal fun resetForeignRelaunchBudget() {
        foreignRelaunchStepId = null
    }

    /**
     * Выдаёт разрешение на один возврат в приложение шага: `true` — бюджет выдан и потрачен,
     * `false` — на этом шаге возврат уже был. Второй возврат не делаем: приложение не
     * поднялось — честный `foreign_window`, а не повторный цикл. internal — для тестируемости.
     */
    internal fun claimForeignRelaunch(stepId: String): Boolean {
        if (foreignRelaunchStepId == stepId) return false
        foreignRelaunchStepId = stepId
        return true
    }

    /**
     * Шаг, для которого прогрев внешнего экрана (Лента виджетов) уже выполнялся: прогрев —
     * один раз на шаг, иначе повтор цикла жжёт бюджет и дёргает рабочий стол. Обнуляется
     * новым прогоном ([resetWarmUpBudget]).
     */
    private var warmUpClaimStepId: String? = null

    /** Новый прогон — новый бюджет прогрева. */
    internal fun resetWarmUpBudget() {
        warmUpClaimStepId = null
    }

    /** `true` — прогрев на этом шаге ещё не делался (бюджет выдан и потрачен). */
    internal fun claimWarmUp(stepId: String): Boolean {
        if (warmUpClaimStepId == stepId) return false
        warmUpClaimStepId = stepId
        return true
    }

    /** Остаток бюджета шага (Long.MAX_VALUE, если дедлайн не задан — unit-тесты). */
    private fun remainingBudgetMs(): Long =
        if (stepDeadlineMs <= 0L) Long.MAX_VALUE else stepDeadlineMs - System.currentTimeMillis()

    /**
     * Окно «цель дорисовалась после провала уровня»: не больше [APP_SCREEN_WAIT_MS] и всегда
     * с резервом бюджета на тумблер ([TOGGLE_BUDGET_RESERVE_MS]) — ожидание не имеет права
     * оставить шаг без времени на само действие (<=0 — ожидания нет).
     */
    internal fun targetGraceBudgetMs(budgetMs: Long = remainingBudgetMs()): Long {
        if (budgetMs == Long.MAX_VALUE) return APP_SCREEN_WAIT_MS
        return minOf(APP_SCREEN_WAIT_MS, budgetMs - TOGGLE_BUDGET_RESERVE_MS)
    }

    /** Остаток бюджета шага НАД резервом на тумблер и verify (окна msa не едят это время). */
    internal fun budgetAboveReserveMs(): Long {
        val budget = remainingBudgetMs()
        if (budget == Long.MAX_VALUE) return budget
        return budget - TOGGLE_BUDGET_RESERVE_MS
    }

    /**
     * Окно АКТИВАЦИИ кнопки отзыва: разобрали отсчёт в подписи («Отозвать (9 с)») — ждём
     * ровно N плюс запас [MSA_ACTIVATION_MARGIN_MS] и один опрос; не разобрали — фолбэк на
     * полный [MSA_REVOKE_WAIT_MAX_MS]. Сверху окно урезается остатком бюджета НАД резервом
     * ([budgetAboveReserveMs]): ожидание не имеет права оставить шаг без времени на тумблер
     * и verify. Ранний выход по кликабельной кнопке делает запас бесплатным.
     */
    internal fun msaActivationWindowMs(countdownSeconds: Int?, budgetAboveReserveMs: Long): Long {
        val requested = countdownSeconds?.let { it * 1_000L + MSA_ACTIVATION_MARGIN_MS + MSA_CONFIRM_POLL_MS }
            ?: MSA_REVOKE_WAIT_MAX_MS
        if (budgetAboveReserveMs == Long.MAX_VALUE) return requested
        return minOf(requested, budgetAboveReserveMs.coerceAtLeast(0L))
    }

    /** Окно SETTLE: не больше [MSA_PROGRESS_CLOSE_MAX_MS] и не больше остатка над резервом. */
    internal fun msaSettleWindowMs(budgetAboveReserveMs: Long): Long {
        if (budgetAboveReserveMs == Long.MAX_VALUE) return MSA_PROGRESS_CLOSE_MAX_MS
        return minOf(MSA_PROGRESS_CLOSE_MAX_MS, budgetAboveReserveMs.coerceAtLeast(0L))
    }

    /**
     * Решение о повторе тапа в фазе settle — ЧИСТАЯ функция: время приходит уже посчитанным,
     * системных часов внутри нет (иначе в `runTest` виртуальное время не двигает настенное и
     * решение непроверяемо).
     *
     * Повтор запрещён, если остаток фазового окна меньше одного опроса: вторая фаза получила бы
     * нулевое окно и дала `settle_window_zero`, хотя практического смысла у повтора уже нет.
     * В фазе прогресса кнопки нет по построению, поэтому прогресс запрещает повтор явно.
     */
    internal fun msaRetryDecision(
        alreadyRetried: Boolean,
        buttonPresent: Boolean,
        progressPresent: Boolean,
        elapsedSinceTapMs: Long,
        elapsedSincePhaseStartMs: Long,
        remainingPhaseMs: Long
    ): Boolean = !alreadyRetried &&
        buttonPresent &&
        !progressPresent &&
        elapsedSinceTapMs >= MSA_SETTLE_RETRY_MIN_MS &&
        elapsedSincePhaseStartMs <= MSA_REVOKE_SETTLE_MAX_MS &&
        remainingPhaseMs >= MSA_CONFIRM_POLL_MS

    /** Сигнал завершения отзыва: диалог подтверждённо ушёл ИЛИ строка читается в цели. */
    private enum class RevokeSettleSignal { DIALOG_GONE, ROW_IN_TARGET }

    /**
     * Одно наблюдение фазы settle. `signal = null` — подтверждения нет: диалог на экране
     * ([dialogPresent]) либо состояние неизвестно ([unknown], корень недоступен/дерево пустое).
     */
    private data class RevokeSettleObservation(
        val signal: RevokeSettleSignal?,
        val dialogPresent: Boolean,
        val unknown: Boolean,
        val buttonPresent: Boolean,
        val progressPresent: Boolean,
        val rowChecked: Boolean?
    )

    /**
     * Одно чтение для фазы settle. Побочных эффектов нет: только чтение дерева и recycle узлов.
     * Пустой корень — НЕИЗВЕСТНОЕ состояние, а не отсутствие диалога: иначе два пустых чтения
     * при переходе окон подтверждали бы «диалог ушёл» и обрывали ожидание.
     */
    private fun readRevokeObservation(
        confirmTexts: List<String>,
        step: SimpleSteps.Step,
        switchTexts: List<String>
    ): RevokeSettleObservation {
        val root = service.rootInActiveWindow ?: return RevokeSettleObservation(
            signal = null,
            dialogPresent = false,
            unknown = true,
            buttonPresent = false,
            progressPresent = false,
            rowChecked = null
        )
        try {
            val dialog = readRevokeDialog(confirmTexts, root)
            try {
                if (dialog.present) {
                    return RevokeSettleObservation(
                        signal = null,
                        dialogPresent = true,
                        unknown = false,
                        buttonPresent = dialog.button != null,
                        progressPresent = dialog.progressNode != null,
                        rowChecked = null
                    )
                }
                if (root.childCount == 0) {
                    return RevokeSettleObservation(null, false, true, false, false, null)
                }
                val node = findSwitchByText(root, switchTexts)
                val checked = node?.let { SwitchFinder.isChecked(it) }
                recycleNode(node)
                val signal = if (checked == step.targetChecked) RevokeSettleSignal.ROW_IN_TARGET
                else RevokeSettleSignal.DIALOG_GONE
                return RevokeSettleObservation(signal, false, false, false, false, checked)
            } finally {
                dialog.recycle()
            }
        } finally {
            recycleNode(root)
        }
    }

    /**
     * Тот же путь, что [waitFor], но для стабильного значения: урезает окно остатком бюджета,
     * пишет диагностику и метрику ИЗ OUTCOME (ручных счётчиков нет) и отдаёт последнее
     * наблюдение — по нему вызывающий различает «не стабилизировалось» и «неизвестно».
     */
    private suspend fun <T : Any> waitForStable(
        stepId: String,
        reason: String,
        timeoutMs: Long,
        pollMs: Long = WAIT_POLL_MS,
        confirmations: Int = 1,
        signal: suspend () -> T?
    ): UiWait.StableOutcome<T> {
        val budget = remainingBudgetMs()
        val limit = if (budget == Long.MAX_VALUE) timeoutMs
        else minOf(timeoutMs, budget.coerceAtLeast(0L))
        val outcome = UiWait.untilStable(
            timeoutMs = limit,
            pollMs = pollMs,
            confirmations = confirmations,
            isCancelled = { cancelled },
            signal = signal
        )
        StepDiagnostics.wait(stepId, reason, outcome.elapsedMs, outcome.hit, outcome.reads)
        stepMetrics.recordWait(outcome.elapsedMs, outcome.hit, outcome.reads)
        return outcome
    }

    /**
     * Единая точка ожидания UI: опрос [pollMs] (150..250 мс), ранний выход по
     * [condition], [confirmations] чтений ПОДРЯД для важных состояний и жёсткий
     * лимит — не больше запрошенного [timeoutMs] и не больше остатка бюджета шага
     * (бюджеты шагов механизм не увеличивает). Каждое ожидание видно в диагностике
     * ([StepDiagnostics.wait], `event=WAIT reason=… elapsed=…`).
     */
    private suspend fun waitFor(
        stepId: String,
        reason: String,
        timeoutMs: Long,
        pollMs: Long = WAIT_POLL_MS,
        confirmations: Int = 1,
        condition: suspend () -> Boolean
    ): Boolean {
        val budget = remainingBudgetMs()
        val limit = if (budget == Long.MAX_VALUE) timeoutMs
        else minOf(timeoutMs, budget.coerceAtLeast(0L))
        val outcome = UiWait.until(
            timeoutMs = limit,
            pollMs = pollMs,
            confirmations = confirmations,
            isCancelled = { cancelled },
            condition = condition
        )
        StepDiagnostics.wait(stepId, reason, outcome.elapsedMs, outcome.hit, outcome.reads)
        // Метрика копится ВНУТРИ существующего механизма: новых ожиданий и чтений не появляется.
        stepMetrics.recordWait(outcome.elapsedMs, outcome.hit, outcome.reads)
        return outcome.hit
    }

    /** Подписи приложений для проверки входа notif_*-шагов (кэш на прогон). */
    private val appLabelCache = HashMap<String, String>()

    // ─── Fresh-device state ───────────────────────────────────────────────
    private var freshDeviceDismisses = 0
    private var freshDeviceActive = false
    private var mutedForFreshDevice = false
    private var originalVolume: Int = -1

    /** Громкость, снятая на время шага с `muteMediaOnLaunch` (Mi Video: автоплей промо). */
    private var mutedForStep: Int = -1

    private fun muteMediaVolume(): Int {
        val audio = service.getSystemService(AudioManager::class.java) ?: return -1
        val prev = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        // Лог всегда, включая «глушить нечего»: без него отсутствие строки `was=N`
        // неотличимо от «шаг вообще не глушил» — ровно так выглядел прогон rmuojptft
        // (`media volume restored to 0` без строки mute).
        if (prev > 0) {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            AppLog.i(TAG, "media muted (was=$prev, ringer=${audio.ringerMode})")
        } else {
            AppLog.i(TAG, "media mute skipped (already silent, ringer=${audio.ringerMode})")
        }
        return prev
    }

    /** Возврат громкости с фактическим подтверждением: лог пишет, что вышло на деле. */
    private fun restoreMediaVolume(prev: Int) {
        if (prev < 0) return
        val audio = service.getSystemService(AudioManager::class.java) ?: return
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, prev, 0)
        val now = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        AppLog.i(TAG, "media volume restored to $prev (actual=$now)")
    }

    internal fun markFreshDevice() {
        if (freshDeviceActive) return
        freshDeviceActive = true
        freshDeviceDismisses = 0
        originalVolume = muteMediaVolume()
        mutedForFreshDevice = originalVolume > 0
    }

    /**
     * Выход шага (в том числе cancel/timeout/исключение — вызывается из finally прогона).
     * Порядок восстановления важен: сначала ШАГОВАЯ громкость, затем снапшот свежего устройства —
     * обратный порядок обнулял `originalVolume` и делал ветку возврата мёртвой (прогон rmuojptft).
     */
    internal fun cleanupFreshDevice() {
        restoreStepMute()
        if (!freshDeviceActive) return
        if (mutedForFreshDevice) restoreMediaVolume(originalVolume)
        freshDeviceActive = false
        mutedForFreshDevice = false
        originalVolume = -1
    }

    /**
     * Шаги с `muteMediaOnLaunch` (Mi Video) открываются с автопроигрыванием промо-ролика:
     * медиа-звук глушится на время шага и возвращается в [restoreStepMute].
     */
    internal fun muteForStepIfNeeded(step: SimpleSteps.Step) {
        restoreStepMute()
        if (step.launchPackage == null || !SemanticCatalog.muteMediaOnLaunch(step.id)) return
        val prev = muteMediaVolume()
        if (prev < 0) return
        mutedForStep = prev
        AppLog.i(TAG, "media muted for step ${step.id} (muteMediaOnLaunch, was=$prev)")
    }

    /**
     * Возврат шаговой громкости. Состояние свежего устройства здесь НЕ трогаем:
     * `freshDeviceDismisses`/`originalVolume` принадлежат [cleanupFreshDevice], и их
     * сброс отсюда делал возврат громкости мёртвой веткой (прогон rmuojptft).
     */
    internal fun restoreStepMute() {
        if (mutedForStep < 0) return
        val was = mutedForStep
        mutedForStep = -1
        restoreMediaVolume(was)
    }

    private fun freshDeviceDismiss(text: String): Boolean {
        if (!freshDeviceActive || freshDeviceDismisses >= FRESH_DEVICE_DISMISS_LIMIT) return false
        freshDeviceDismisses++
        AppLog.i(
            TAG,
            "fresh-device dismiss ($freshDeviceDismisses/$FRESH_DEVICE_DISMISS_LIMIT): '$text'"
        )
        return true
    }

    // ─── Public API ───────────────────────────────────────────────────────

    /**
     * Гейт целостности оверлея: в обычном прогоне окно прогресса обязано быть на экране, в канале
     * отката ([AdbEnablerService.reverseSimpleToggles]) его нет вовсе — окно показывает MainActivity,
     * а не раннер, и безусловный гейт фейлил каждый шаг отката `overlay_lost` (прогоны rmuebpgnr,
     * rmueihkd3: `reverseSimpleToggles done: 0/11`). Задаётся на время прогона параметром [run].
     */
    // internal — для тестируемости (SimpleRunnerOverlayGateTest).
    internal var overlayGateRequired: Boolean = true

    /**
     * Канал отката ([overlayGateRequired] = false): ухода на рабочий стол нет — приложение-инициатор
     * обязано остаться видимым, иначе MIUI блокирует запуск приложения шага как фоновый (прогон
     * rmuftmq29: reverse `music_sys` → timeout). В обычном прогоне рабочий стол нужен: оверлей
     * остаётся верхним окном, навигация начинается с известной точки.
     */
    // internal — для тестируемости (SimpleRunnerOverlayGateTest).
    internal fun needsHomeBeforeAppLaunch(): Boolean = overlayGateRequired

    /**
     * Контекст отката текущего шага: не-null означает «идёт возврат к исходным
     * состояниям». Доп. цели берут целевое состояние из снапшота, а не из каталога,
     * и в этом режиме снапшот НЕ перезаписывается (см. [ReverseExtras]).
     */
    private var reverseCtx: ReverseContext? = null

    /**
     * [requireOverlay] = false запускает шаг вне Простого режима (канал отката):
     * навигация выполняется без проверки окна прогресса и без ухода на рабочий стол.
     */
    fun run(
        step: SimpleSteps.Step,
        profile: RomProfile,
        requireOverlay: Boolean = true,
        /** Не-null — шаг выполняется как откат: целевые состояния берутся из снимка. */
        reverse: ReverseContext? = null,
        callback: (Result) -> Unit
    ) {
        cancel()
        cancelled = false
        // Новое исполнение шага — свой лимит опросов стен (см. [onStepExecutionStart]).
        onStepExecutionStart()
        reverseCtx = reverse
        // Экран-старт отката: предыдущий шаг мог оставить своё приложение, и маршрут
        // следующего шага не подтверждался. Пишем фактический старт, чтобы приёмка видела
        // точку старта, а не догадывалась о ней.
        if (reverse != null) {
            val startRoot = service.rootInActiveWindow
            AppLog.i(TAG, "reverse start step=${step.id} screen=${startRoot?.packageName?.toString() ?: "?"}")
            recycleNode(startRoot)
        }
        overlayGateRequired = requireOverlay
        isRunning = true
        currentStepId = step.id
        lastFailureReason = null
        lastReadSwitchState = null
        lastRevokeReason = REASON_REVOKE_NOT_CONFIRMED
        // A.2: одноразовые снимки считаются на ПРОГОН (`StepDiagnostics.currentRunId()`), а не на
        // исполнение шага — сброс живёт в [claimSnapshotCase].
        entryPackages.clear()
        // Кандидаты входа резолвятся заново на каждый шаг: состав пакетов мог измениться.
        entryCandidatesStepId = null
        entryCandidatesCache = emptyList()
        romProfile = profile
        // Семантика шага (keywords/markers/consent) должна быть загружена.
        SemanticCatalog.ensureLoaded(service)
        // Выбираем вариант каталога по fingerprint (global_ru / cn_hyperos).
        AdaptiveCatalog.selectVariant(service, profile)

        val timeout = computeTimeout(step, profile)
        AppLog.i(TAG, "Executing step: ${step.id} (timeout ${timeout}ms)")
        // Метрика шага начинается с нуля ЯВНО на входе: иначе числа второго шага включали бы
        // первый (наблюдательный инструмент не имеет права искажать картину шага).
        stepMetrics.reset()
        // Дедлайн нужен фазе тумблера: перед тапом проверяем остаток бюджета (S2).
        stepDeadlineMs = System.currentTimeMillis() + timeout

        job = scope.launch {
            val start = System.currentTimeMillis()
            // START печатает сервис (`runSimpleStep`) с РЕАЛЬНЫМ индексом шага; дубль от
            // раннера всегда давал `idx=1/N` и путал разбор прогона (rmvimewq4).

            val result = try {
                val r = withTimeoutOrNull(timeout) { runInternal(step, profile) } ?: Result(
                    false,
                    "timeout"
                )

                // P5: перед провалом — повторная проверка состояния. Действие уже
                // отправлено, а подтверждение могло не успеть (MIUI применяет настройку
                // с задержкой, диалог закрывается позже): шаг отчитывался
                // verify_failed/timeout, хотя на устройстве всё применилось.
                val lateVerified = !r.success &&
                    r.reason in LATE_VERIFY_REASONS &&
                    lateVerify(step)
                val effective = if (lateVerified) Result(true, "verified_late") else r

                val root = service.rootInActiveWindow
                StepDiagnostics.stepResult(
                    step.id,
                    effective.success,
                    effective.reason ?: if (effective.success) "ok" else "unknown",
                    System.currentTimeMillis() - start,
                    stepMetrics.snapshot(),
                    root,
                    service
                )

                if (!effective.success) {
                    val failureReason = effective.reason ?: "unknown"
                    DiagnosticSnapshotManager.captureAndSaveSnapshot(
                        service,
                        step.id,
                        failureReason,
                        root,
                        profile,
                        root?.packageName?.toString()
                    )
                    DiagnosticSnapshotManager.captureScreenshot(service, step.id)
                }
                recycleNode(root)
                effective
            } catch (e: CancellationException) {
                // Отмена — не провал шага: исключение пробрасывается (структурная
                // конкурентность), callback(result) после finally не вызывается вовсе —
                // ложного Result(false,"error") из-за отмены не появляется.
                AppLog.i(TAG, "Step ${step.id} cancelled")
                throw e
            } catch (e: Exception) {
                AppLog.e(TAG, "Step ${step.id} failed: ${e.message}", e)
                lastFailureReason = "error"
                Result(false, "error")
            } finally {
                cleanupFreshDevice()
                stepDeadlineMs = 0L
                // Метрика шага закрыта вместе с дедлайном: следующий шаг стартует с нуля даже
                // если этот упал исключением.
                stepMetrics.reset()
                isRunning = false
                currentStepId = null
                reverseCtx = null
            }
            callback(result)
        }
    }

    // П.2: Расчёт адаптивного таймаута. internal — для тестируемости (SimpleRunnerRouteTest).
    internal fun computeTimeout(step: SimpleSteps.Step, profile: RomProfile): Long {
        SPECIAL_TIMEOUTS[step.id]?.let { return it }
        val isApp = step.launchPackage != null
        val drillDepth = step.drillPath.size

        val base = when {
            isApp && drillDepth >= 4 -> APP_VERY_LONG_PATH_TIMEOUT_MS
            isApp && drillDepth == 3 -> APP_LONG_PATH_TIMEOUT_MS
            isApp -> APP_TIMEOUT_MS
            drillDepth >= 5 -> VERY_LONG_PATH_TIMEOUT_MS
            drillDepth == 4 -> LONG_PATH_TIMEOUT_MS
            else -> BASE_TIMEOUT_MS
        }

        // Учёт реальной длины маршрута: пунктов может быть 6 при drillPath=3 (GetApps), и
        // каждая пара «действие + подтверждение» стоит ~2 с — базовых 26 с не хватало на
        // проход целиком (прогон rmuyl4opt: timeout на 3-м пункте). Это именно учёт длины,
        // не поднятие потолка: верхняя граница остаётся прежней.
        val routeBonus = SemanticCatalog.route(step.id).size * ROUTE_ITEM_BUDGET_MS
        // Объявленный каталогом прогрев внешнего экрана оплачивается отдельной надбавкой:
        // без неё повтор маршрута не влезает в бюджет и шаг падает по timeout.
        val warmUpBonus = if (SemanticCatalog.warmUp(step.id) != null) WARMUP_BUDGET_MS else 0L
        val timeout = if (profile.hyperOsHint) (base * HYPEROS_MULTIPLIER).toLong() else base
        return (timeout + routeBonus + warmUpBonus).coerceIn(12_000L, 45_000L)
    }

    /**
     * Причины, при которых действие уже отправлено, а подтверждение не успело: перед
     * провалом шаг проверяет состояние ещё раз и, если оно совпало, отчитывается
     * `verified_late` (P5). Ошибки навигации, отсутствие узла и открытый диалог сюда не
     * входят: там состояние читать нечем, и поздняя проверка дала бы ложный успех.
     */
    private val LATE_VERIFY_REASONS = setOf(
        "timeout",
        "verify_failed",
        "tap_failed"
    )

    /** Фактическое состояние тумблера шага прямо сейчас (null — узла нет). */
    private fun readSwitchState(step: SimpleSteps.Step): Boolean? {
        val root = service.rootInActiveWindow ?: return null
        val node = findSwitchByText(root, searchTextsFor(step))
        val state = node?.let { SwitchFinder.isChecked(it) }
        recycleNode(node); recycleNode(root)
        return state
    }

    /**
     * Поздняя проверка состояния перед объявлением провала: экран подтверждаем
     * маркерами шага (иначе «состояние совпало» можно прочитать на чужом экране),
     * состояние — фактическим чтением тумблера.
     */
    internal suspend fun lateVerify(step: SimpleSteps.Step): Boolean {
        val root = service.rootInActiveWindow ?: return false
        val screenText = collectAllText(root)
        val markers = SemanticCatalog.screenMarkers(step.id)
        val markersOk = markers.isEmpty() ||
            markers.any { TextMatcher.normalizedContains(screenText, it) }
        if (!markersOk) {
            recycleNode(root)
            AppLog.i(TAG, "late verify: markers absent step=${step.id} — провал остаётся")
            return false
        }
        val node = findSwitchByText(root, searchTextsFor(step))
        val actual = node?.let { SwitchFinder.isChecked(it) }
        recycleNode(node); recycleNode(root)
        val ok = actual != null && actual == step.targetChecked
        AppLog.i(
            TAG,
            "late verify: step=${step.id} checked_after=$actual target=${step.targetChecked} ok=$ok"
        )
        StepDiagnostics.note(
            step.id,
            "VERDICT",
            "verified_late=$ok checked_after=$actual target=${step.targetChecked} markers=ok"
        )
        return ok
    }

    fun cancel() {
        // cancel() зовётся перед стартом КАЖДОГО шага: лог только при живой фазе, иначе
        // 141 строка «cancellation requested» маскирует настоящие отмены (прогон rmvjqdfrt).
        val wasRunning = isRunning
        cancelled = true
        job?.cancel()
        isRunning = false
        currentStepId = null
        if (wasRunning) AppLog.i(TAG, "Runner cancellation requested")
    }

    // ─── Internal execution ───────────────────────────────────────────────
    private suspend fun runInternal(stepParam: SimpleSteps.Step, profile: RomProfile): Result {
        // Семантический launchPackage (каталог) дополняет legacy-структуру шага.
        var step = applySemanticLaunchPackage(stepParam)
        if (cancelled) return Result(false, REASON_CANCELLED)

        // Гейт целостности оверлея (Аддендум A4): навигация без окна прогресса запрещена.
        if (!awaitOverlayReadyOrPause()) return Result(false, "overlay_lost")

        // Папки рабочего стола: вход — лаунчер MIUI, маршрут Настроек не используется.
        if (step.actionType == SimpleSteps.ActionType.HOME_FOLDER_TOGGLE) {
            return toggleHomeFolderSuggestions(step)
        }

        // Настройки установщика: активность настроек проверки, установка APK не запускается.
        if (step.actionType == SimpleSteps.ActionType.INSTALLER_SETTINGS_TOGGLE) {
            return toggleInstallerRecommendations(step)
        }

        // RouteScript: явный сценарий маршрута, проверенный руками на этой прошивке, — БЫСТРАЯ ПОДСКАЗКА
        // (3–5 с), а не замена навигации. Дошёл до целевого экрана — тумблер ищет общий хвост шага
        // (гейт уверенности + checked_before + verify); не дошёл — продолжает авто-навигацией
        // (intents → drill → сканер): вариантные пути обязаны оставаться подсказками-фолбэками.
        // Guard чужого окна (P4): семя — пакеты-цели шага ([stepPackagesFor]), дальше набор пополняется
        // по ходу (resolvedPkg, пакеты route-подсказки, пакет подтверждённого входа); остальное — чужое.
        seedEntryPackages(step)
        val routeScript = SemanticCatalog.route(step.id)
        if (routeScript.isNotEmpty()) {
            AppLog.i(TAG, "route script for ${step.id}: ${routeScript.size} шаг(ов) — подсказка, не замена навигации")
            StepDiagnostics.note(step.id, "ROUTE", "script=${routeScript.size}")
            routeScript.forEach { item -> item.confirmPackage.forEach { entryPackages.add(it) } }
            if (executeRouteScript(step, routeScript)) {
                runPreMainExtras(step)
                val routeResult = findAndToggleSwitch(step)
                // Экран маршрута подтверждён, а строки-цели на нём нет: карточка-цель может
                // создаваться только при первом открытии внешнего экрана (Лента виджетов) —
                // прогреваем и повторяем маршрут один раз на шаг (см. [warmUpRetry]).
                if (!routeResult.success && routeResult.reason in WARMUP_REASONS) {
                    warmUpRetry(step, routeScript)?.let { return it }
                }
                return routeResult
            }
            AppLog.w(TAG, "route ${step.id} failed — fallback to auto-nav")
            StepDiagnostics.note(step.id, "ROUTE", "fallback_to_auto_nav")
        }

        // Резолвинг пакета: вариантный каталог + семантическая таблица (visibility-aware).
        // Маршрут варианта может идти через Настройки (appvault_*: Рабочий стол → Лента
        // виджетов) — тогда приложение не запускаем и пакет не резолвим.
        // notif_*: точка входа — системный экран уведомлений приложения
        // (ACTION_APP_NOTIFICATION_SETTINGS). Discovery-скан приложения здесь вреден:
        // его явная компонента открывала ленту App Vault вместо уведомлений (rmu8lzcu9).
        val notifStep = step.id.startsWith("notif_")
        // Пакет-цель notif_*-шага: подпись приложения на экране уведомлений отличает
        // целевой экран от чужого (MIUI 13: неоткрывшийся интент оставлял шаг на
        // «Заблокированном экране», где ключевые слова шага тоже встречаются).
        val notifTarget = if (notifStep) resolveNotifTarget(step) else null
        val settingsEntry = SemanticCatalog.entry(step.id) == ENTRY_SETTINGS || notifStep
        if (notifStep) {
            AppLog.i(TAG, "notif step ${step.id}: маршрут через экран уведомлений Настроек")
            step = step.copy(launchPackage = null)
        } else if (settingsEntry) {
            AppLog.i(TAG, "variant entry=settings for ${step.id} — маршрут через Настройки")
            step = step.copy(launchPackage = null)
        }
        val resolvedPkg = if (settingsEntry) {
            null
        } else {
            AdaptiveCatalog.resolveInstalledPackageForGroup(service, step.id, profile)
                ?: AdaptiveCatalog.packagesForStep(service, step.id, candidatePackages(step), profile)
                    .firstOrNull { isInstalled(it) }
        }
        resolvedPkg?.let { entryPackages.add(it) }

        // Для app-шагов фактический целевой пакет важнее статического launchPackage:
        // иначе GetApps/App Vault уходят на несуществующие market/personalassistant.
        if (step.launchPackage != null && resolvedPkg != null && resolvedPkg != step.launchPackage) {
            AppLog.i(TAG, "launch package for ${step.id}: ${step.launchPackage} -> $resolvedPkg")
            step = step.copy(launchPackage = resolvedPkg)
        }

        // П.6: Умный сброс настроек
        if (step.launchPackage == null) {
            if (!canResumeSettings) resetSettingsToRoot()
        } else if (needsHomeBeforeAppLaunch()) {
            resetToHome()
            delay(300)
        }

        // П.3: Открытие экрана через DirectIntentNavigator + discovery-скан активностей
        val legacyIntents = DirectIntentNavigator.buildIntentsForStep(service, step, resolvedPkg, profile)
        // Stage 3: после каждого интента проверяем экран по merged-маркерам и,
        // если открылся не тот экран, пробуем следующий интент.
        val verifyTexts = searchTextsFor(step)
        // Для шагов-приложений целевой экран достигается бурением, поэтому
        // проверка на этапе интента не нужна (иначе Settings-фолбэк уводит из приложения).
        // CLEAR_DATA_DECLINE идёт в App Info (APPLICATION_DETAILS_SETTINGS), а не в
        // приложение: discovery-скан приложения здесь запрещён (он открывал главный экран).
        // Вариант ОС переопределяет тип шага (Проводник: CLEAR_DATA_DECLINE → тумблер):
        // тогда нужен экран приложения, а не «Сведения о приложении», иначе шаг уходил
        // в App Info и падал (прогон rmu8lzcu9, filemanager).
        val variantToggle =
            SemanticCatalog.variantControl(step.id) == SemanticCatalog.ActionType.TOGGLE
        val isAppStep = step.launchPackage != null &&
            (step.actionType != SimpleSteps.ActionType.CLEAR_DATA_DECLINE || variantToggle)
        // Discovery: явная компонента из candidates первична, неявный LAUNCHER — фолбэк.
        val plan = ScanOrchestrator.planNavigation(
            context = service,
            pkg = resolvedPkg.takeIf { isAppStep },
            legacyIntents = legacyIntents,
            keywords = verifyTexts + step.id.split('_'),
            cache = prefs
        )
        // Причина нуля скана видна в StepDiag: тихая деградация запрещена.
        StepDiagnostics.note(
            step.id,
            "SCAN",
            "reason=${plan.scanReason} candidates=${plan.candidates.size} cached=${plan.fromCache}"
        )
        val intents = plan.orderedIntents()
        // Для шагов-приложений первым идёт launcher-интент от PackageManager: только
        // он открывает приложение стабильно (GetApps: внутренние активности сканера
        // окно не поднимают, и 4 попытки × 6 c съедали бюджет шага — прогон rmua0pt7i,
        // getapps → timeout). Остальная цепочка остаётся фолбэком.
        val pmLauncher = if (isAppStep) {
            resolvedPkg?.let { pkg ->
                runCatching { service.packageManager.getLaunchIntentForPackage(pkg) }
                    .getOrNull()
                    ?.addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                    )
            }
        } else {
            null
        }
        val attemptIntents = if (pmLauncher != null) listOf(pmLauncher) + intents else intents
        var screenOpened = false
        for (intent in attemptIntents) {
            if (cancelled) return Result(false, REASON_CANCELLED)
            try {
                service.startActivity(intent)
                screenOpened = true
                if (isAppStep) {
                    // Для app-шагов: ждём целевой пакет в foreground с непустым
                    // деревом. Пакет уже на переднем плане — короткое окно (уровень
                    // входа появится быстрее), иначе полное окно готовности.
                    val alreadyForeground = activePackage().equals(resolvedPkg, ignoreCase = true)
                    val readyWait = if (alreadyForeground) {
                        APP_SCREEN_WAIT_FOREGROUND_MS
                    } else {
                        APP_READY_WAIT_MS
                    }
                    if (awaitForegroundApp(step.id, resolvedPkg, readyWait)) {
                        AppLog.i(TAG, "App launched: $resolvedPkg, tree=true")
                        break
                    }
                    screenOpened = false
                } else if (
                    awaitEntryScreen(
                        step,
                        notifTarget,
                        verifyTexts,
                        CONTENT_WAIT_MS,
                        entryGatePackage(intent)
                    )
                ) {
                    // P4: пакет подтверждённого входа — своё окно для этого шага.
                    activePackage()?.let { entryPackages.add(it) }
                    break
                } else if (onTargetScreen(step)) {
                    // S6: цель уже на экране (строки + маркеры шага совпали) — следующий
                    // интент не нужен, drill тоже (sys_recommendations стоял на цели).
                    AppLog.i(TAG, "intent unconfirmed but target screen already reached: ${step.id}")
                    activePackage()?.let { entryPackages.add(it) }
                    break
                } else {
                    AppLog.w(TAG, "Экран не подтверждён после интента, пробуем следующий")
                }
            } catch (e: Exception) {
                AppLog.w(TAG, "DirectIntentNavigator failed: ${e.message}")
            }
        }

        if (!screenOpened) {
            for (intent in step.intents) {
                if (cancelled) return Result(false, REASON_CANCELLED)
                try {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    service.startActivity(intent)
                    screenOpened = true
                    break
                } catch (e: Exception) {
                    AppLog.w(TAG, "step.intents fallback failed: ${e.message}")
                }
            }
        }

        // Последний рубеж для app-шагов без CATEGORY_LAUNCHER (Безопасность, Загрузки,
        // GetApps): launcher-интент у PackageManager — он не зависит от того, нашёл ли
        // его queryIntentActivities. Без этого шаги объявлялись no_screen_opened.
        if (!screenOpened) {
            val pkg = step.launchPackage
            if (pkg != null) {
                val launch = runCatching { service.packageManager.getLaunchIntentForPackage(pkg) }
                    .getOrNull()
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { service.startActivity(launch) }
                        .onSuccess {
                            AppLog.i(TAG, "launcher intent from PackageManager for $pkg")
                            screenOpened = true
                        }
                        .onFailure { AppLog.w(TAG, "pm launcher intent failed for $pkg: ${it.message}") }
                } else {
                    AppLog.w(TAG, "no launcher intent for $pkg — шаг без точки входа")
                }
            }
        }

        if (!screenOpened) return Result(false, "no_screen_opened")

        // Пауза после запуска стала опросной: для app-шага выходим сразу, как только
        // целевой пакет в foreground с непустым деревом, для settings-шага — как только
        // экран сменился. Слепые 1200/450 мс не тратятся, когда готовность уже есть.
        if (step.launchPackage != null) {
            val pkg = step.launchPackage
            waitFor(
                stepId = step.id,
                reason = WAIT_APP_ENTRY,
                timeoutMs = APP_LAUNCH_DELAY_MS,
                pollMs = WAIT_POLL_FAST_MS
            ) {
                val root = service.rootInActiveWindow
                val ok = root?.packageName?.toString() == pkg && root.childCount > 0
                recycleNode(root)
                ok
            }
        } else {
            waitFor(
                stepId = step.id,
                reason = WAIT_UI_SETTLE,
                timeoutMs = UI_SETTLE_DELAY_MS,
                pollMs = WAIT_POLL_FAST_MS
            ) { onTargetScreen(step) }
        }
        // Mi Video (muteMediaOnLaunch): промо-ролик стартует со звуком — глушим до
        // запуска, возвращаем громкость в конце шага (restoreStepMute).
        muteForStepIfNeeded(step)
        // Закрытие видеорекламы при запуске приложения (Mi Music, GetApps и др.).
        // Реклама блокирует доступ к настройкам — ищем крестик или кнопку "Пропустить".
        // P4: на чужом окне крестик не ищем — тап ушёл бы в чужое приложение.
        if (step.launchPackage != null && !isForeignWindowFor(step)) {
            ConsentWallHandler.dismissVideoAdsUntilSettled(service, step.id)
        }
        // Единая точка входа для системных диалогов (welcome/permission/dismiss, Аддендум B)
        val consentHandled = handleConsentWalls(step)
        if (consentHandled > 0 && !isForegroundTarget(step, resolvedPkg)) {
            // Стена согласия могла увести с целевого экрана: один relaunch, дальше — без догадок.
            AppLog.w(TAG, "consent accepted but fg not target for ${step.id} — relaunch once")
            if (relaunchOnce(intents)) {
                // Ждём ЦЕЛЕВОЕ окно опросом: смена текста экрана наступала раньше, чем
                // приложение выходило на передний план, и шаг продолжался из чужого окна
                // (security_sys, прогон rmuwvcqiw: not_applicable из корня Настроек).
                waitFor(
                    stepId = step.id,
                    reason = WAIT_APP_ENTRY,
                    timeoutMs = APP_SCREEN_WAIT_MS,
                    pollMs = WAIT_POLL_MS
                ) { isForegroundTarget(step, resolvedPkg) }
                handleConsentWalls(step)
            }
        }

        // Навигация по маршруту: авторитетный drillPath варианта ОС, иначе legacy + подсказки каталога.
        // skipDrill каталога означает «интент уже открыл целевой экран» — бурение не нужно.
        val mergedDrillPathBase = if (AdaptiveCatalog.isDrillSkipped(service, step.id)) {
            AppLog.i(TAG, "drill skipped by catalog flag id=${step.id}")
            emptyList()
        } else {
            semanticDrillPath(
                step,
                AdaptiveCatalog.mergeDrillPath(service, step.id, step.drillPath)
            )
        }
        // S6: на старте drill цель могла быть уже открыта (в т.ч. интентом выше) —
        // бурение уровня 1 тогда лишнее и ломает уже открытый экран.
        var mergedDrillPath = mergedDrillPathBase
        if (mergedDrillPath.isNotEmpty() && onTargetScreen(step)) {
            AppLog.i(TAG, "drill skipped: already on target screen for ${step.id}")
            StepDiagnostics.note(step.id, "DRILL", "skipped_already_on_target")
            mergedDrillPath = emptyList()
        }
        // Интенты MIUI умеют открывать не тот подэкран (msa: APP_PERM_EDITOR ведёт в
        // «Конфиденциальность» → «Разрешения»). Если после интентов мы не на корне
        // Настроек и цель шага не видна — возвращаемся в корень: drill пойдёт от
        // известной точки, а не с середины чужого экрана (прогон rmu8lzcu9).
        // S5: settings-шаг без подтверждённого интента продолжает drill С ТЕКУЩЕГО экрана.
        // Re-anchor в корень Настроек — только если мы вне Настроек И целевых строк нет
        // вовсе. App-шаги (launchPackage != null) в корень не возвращаются никогда.
        if (step.launchPackage == null && mergedDrillPath.isNotEmpty() && !onTargetScreen(step)) {
            // Интент мог открыть ЦЕЛЕВОЕ приложение шага (sys_recommendations:
            // AppManagerMainActivity в SecurityCenter). Возврат в корень Настроек в этом
            // случае уничтожал уже открытый маршрут: шаг уходил в основные Настройки и
            // ничего там не находил (прогон rmuk2wjx2, шаг 2 — «интент сработал, робот
            // ушёл в Настройки»). Признак «мы в приложении интента» — пакет текущего
            // окна равен пакету первого явного интента шага.
            val intendedPkg = intents.firstOrNull { it.component != null }?.component?.packageName
            val inIntendedApp = intendedPkg != null && activePackage() == intendedPkg
            // P4: вход шага мог подтвердиться в пакете интента или в фактическом окне —
            // запоминаем оба, чтобы guard чужого окна не остановил законную навигацию.
            intendedPkg?.let { entryPackages.add(it) }
            if (inIntendedApp) activePackage()?.let { entryPackages.add(it) }
            val inSettings = activePackage() == SETTINGS_PACKAGE || isSettingsRoot()
            val targetRows = verifyTexts + SemanticCatalog.screenMarkers(step.id)
            if (inSettings || inIntendedApp || screenHasAny(targetRows)) {
                AppLog.i(
                    TAG,
                    "intent unconfirmed — continuing drill from current screen (${step.id})" +
                        if (inIntendedApp) " [entry app $intendedPkg]" else ""
                )
            } else {
                AppLog.i(
                    TAG,
                    "settings step ${step.id}: left Settings, no target rows — re-anchor to root"
                )
                canResumeSettings = false
                resetSettingsToRoot()
            }
        }
        // Откат: предыдущий шаг мог оставить своё окно, а drill-шаг с пустым legacy
        // launchPackage попадает в ветку «settings-шаг» и бурит ЧУЖОЙ экран (прогон
        // rmv5fd8wl: carousel стартовал с com.google.android.gms, бурил Настройки и отдал
        // low_confidence). Экран шага подтверждается МАРКЕРАМИ ([onTargetScreen]): пакет цели
        // в фокусе без маркеров — это карточки и под-экраны приложения (appvault_services:
        // «Уже добавлено…»), с них drill давал confirm_miss ×3 — такой экран считается
        // нейтральным и требует возврата на корень маршрута.
        if (mergedDrillPath.isNotEmpty()) {
            val onStepScreen = { onTargetScreen(step) }
            // Кандидаты входа резолвятся один раз на шаг (мемо внутри): в цикле только чтение.
            val entryResolvable = reverseEntryCandidates(step).isNotEmpty()
            // Вход, который резолвится в нейтральное окно (Настройки/лаунчер), не доказывает,
            // что шаг на своём экране: условие «пакет в фокусе» истинно ещё ДО запуска, и
            // попытка сгорает за 15 мс, а шаг уходит в слепой drill (прогон rmvjqdfrt:
            // carousel — три повтора за 300 мс, бурение «Блокировки экрана» вместо приложения).
            val entryLeadsToNeutral = reverseEntryCandidates(step).firstOrNull()
                ?.let { intentTargetPackage(it) }
                ?.let { isNeutralEntryPackage(it) } == true
            var attempts = 0
            var neutralLogged = false
            var immediateEntryDone = false
            var wallsHandled = 0
            while (true) {
                // Стена согласия над целевым приложением (PrivacyGrantDialog Загрузок поднимает
                // com.android.settings) выглядит «нейтральным окном»: без принятия цикл повторяет
                // вход, бюджет кончается, а слепой drill гасит диалог тапом по dim-фону = отказ
                // (прогон rmvikvzqm: downloads FAIL timeout, шаг не восстановлен). Принимаем стену
                // и пересчитываем решение; число принятий ограничено, чтобы вечная стена не крутила
                // цикл. Только откат: форвардный путь зовёт обработчик стен до входа.
                if (shouldHandleWallBeforeEntry(reverseCtx != null, wallsHandled)) {
                    val walls = handleConsentWalls(step)
                    if (walls > 0) {
                        wallsHandled++
                        AppLog.i(
                            TAG,
                            "reverse entry: ${step.id} consent walls=$walls handled before entry " +
                                "(wall=$wallsHandled/$MAX_REENTRY_WALLS)"
                        )
                        StepDiagnostics.note(step.id, "CONSENT", "reverse_wall_handled=$walls")
                        continue
                    }
                }
                val decision = ReverseExtras.entryLoopDecision(
                    reverse = reverseCtx != null,
                    onStepScreen = onStepScreen,
                    foreignWindow = { isForeignWindowFor(step) },
                    // Повтор входа без интентов ничего не изменит — шаг сразу бурит текущий экран.
                    hasIntents = step.intents.isNotEmpty(),
                    attempts = attempts,
                    maxAttempts = MAX_REENTRY_ATTEMPTS,
                    immediateEntryDone = immediateEntryDone,
                    budgetAboveReserveMs = remainingBudgetMs() - REENTRY_RESERVE_MS,
                    // Рантайм-резолв: нерезолвящийся вход не повторяется (D3, прогон rmvgvhbzu).
                    entryResolvable = entryResolvable,
                    // Вход в нейтральное окно: повтор не меняет экран (см. выше).
                    entryLeadsToNeutral = entryLeadsToNeutral,
                    // Пакет шага уже на переднем плане без модального окна поверх: повтор
                    // входа экран не изменит (прогон rmvseehl4: music_sys — три повтора при
                    // открытом плеере, затем attempts_exhausted). Предикат ленивый: форвард
                    // за чтение окна не платит.
                    packageInFocus = { isStepPackageCleanlyInFocus(step) }
                )
                // Нейтральное окно фиксируем один раз на шаг: причина видна и в логе, и в DIAG.
                if (decision.neutralWindow && !neutralLogged) {
                    neutralLogged = true
                    AppLog.i(
                        TAG,
                        "reverse_drill_from_neutral screen=${activePackage() ?: "-"} step=${step.id}"
                    )
                    StepDiagnostics.note(step.id, "DRILL", "reverse_drill_from_neutral")
                }
                when (decision.action) {
                    ReverseEntryAction.CONTINUE_DRILL -> {
                        if (attempts > 0 || decision.stopReason != null) {
                            // Причина останова обязательна: без неё выход из цикла на первом же
                            // обороте после немедленного входа был невидим в логе (rmve63243).
                            val reason = decision.stopReason ?: "-"
                            AppLog.w(
                                TAG,
                                "reverse_drill_fallback attempts=$attempts reason=$reason " +
                                    "screen=${activePackage() ?: "-"} budget=${remainingBudgetMs()}ms " +
                                    "reserve=${REENTRY_RESERVE_MS}ms step=${step.id}"
                            )
                            StepDiagnostics.note(
                                step.id,
                                "DRILL",
                                "reverse_drill_fallback attempts=$attempts" +
                                    (decision.stopReason?.let { " reason=$it" } ?: "")
                            )
                        }
                        break
                    }
                    ReverseEntryAction.SKIP_ENTRY_FOREGROUND -> {
                        // Не попытка: счётчик не растёт, бюджет входа не тратится (контракт
                        // ReverseEntryDecision.attempt — «для действий без повтора остаётся
                        // прежним»). Сразу к уровням.
                        AppLog.i(
                            TAG,
                            "reverse_reentry_skipped reason=already_foreground " +
                                "screen=${activePackage() ?: "-"} step=${step.id} " +
                                "budget=${remainingBudgetMs()}ms"
                        )
                        StepDiagnostics.note(
                            step.id,
                            "DRILL",
                            "reverse_reentry_skipped reason=already_foreground"
                        )
                        break
                    }
                    ReverseEntryAction.FAIL_SCREEN_NOT_REACHED -> {
                        // Чужое окно: в него не возвращаемся и его не бурим. Причина в логе —
                        // чего не хватило: потолка попыток или остатка над резервом.
                        AppLog.w(
                            TAG,
                            "reverse entry: ${step.id} screen not reached — foreign window " +
                                "'${activePackage() ?: "-"}' after $attempts attempts " +
                                "reason=${decision.stopReason ?: "-"} budget=${remainingBudgetMs()}ms " +
                                "reserve=${REENTRY_RESERVE_MS}ms"
                        )
                        StepDiagnostics.note(step.id, "DRILL", "screen_not_reached attempts=$attempts")
                        return Result(false, REVERSE_SCREEN_NOT_REACHED)
                    }
                    ReverseEntryAction.DRILL_FROM_NEUTRAL -> {
                        // Один немедленный вход от КОРНЯ маршрута — и правило пересчитывается
                        // заново, потому что приложение могло подняться не сразу. Обрыв цикла
                        // после первого входа ронял app-шаги в откате (прогон rmve63243:
                        // `done 15/22`, `reverse_drill_from_neutral ok=false` ×5 у music_sys,
                        // security_sys, downloads, mivideo, shareme).
                        immediateEntryDone = true
                        reEnterStepRoot(step)
                    }
                    ReverseEntryAction.RETRY_ENTRY -> {
                        attempts = decision.attempt
                        // Текст различает причину: цикл шёл через нейтральное окно или через чужое.
                        val state = if (decision.neutralWindow) "still neutral" else "not on step screen"
                        AppLog.w(
                            TAG,
                            "reverse entry: ${step.id} $state " +
                                "screen=${activePackage() ?: "-"} attempt=$attempts" +
                                "/$MAX_REENTRY_ATTEMPTS budget=${remainingBudgetMs()}ms " +
                                "reserve=${REENTRY_RESERVE_MS}ms"
                        )
                        StepDiagnostics.note(step.id, "DRILL", "reverse_reentry attempt=$attempts")
                        retryEnterStep(step)
                    }
                }
            }
        }
        // Resume: если интент уже открыл нужный экран, начинаем с текущего уровня
        // (совпадение с целью шага отменяет бурение вовсе).
        val startLevel = if (mergedDrillPath.isEmpty()) 0 else resumeDrillIndex(step, mergedDrillPath)
        // Экран приложения готов к бурению только после загрузки его UI (GetApps:
        // сплэш «Официальный магазин от Xiaomi» → магазин с нижней навигацией).
        // Resume (startLevel>0) и шаги Настроек/CLEAR_DATA (App Info) не ждут:
        // экран уже подтверждён интентом либо приложение шага не открывается.
        // Маршрут, который сам открывает экран (первый пункт — интент), подтверждает вход
        // своим гейтом; ожидание уровня входа жгло ~4 с впустую (прогон rmuyl4opt, getapps:
        // `WAIT app_entry hit=false` перед полностью рабочим маршрутом).
        val routeOpensScreen = routeScript.firstOrNull()?.intent != null
        if (isAppStep && mergedDrillPath.isNotEmpty() && !routeOpensScreen) {
            val foreground = resolvedPkg != null &&
                activePackage().equals(resolvedPkg, ignoreCase = true)
            awaitAppScreenReady(step, mergedDrillPath, APP_SCREEN_WAIT_MS, startLevel, foreground)
        }
        var drillFailure: String? = null
        if (mergedDrillPath.isNotEmpty() && startLevel < mergedDrillPath.size) {
            if (startLevel > 0) AppLog.i(TAG, "drill: resume at level $startLevel for ${step.id}")
            if (step.preDrillWaitMs > 0) delay(step.preDrillWaitMs)
            // Окно «цель дорисовалась» — не более одного раза на шаг (см. ниже).
            var targetGraceSpent = false
            for (levelIndex in startLevel until mergedDrillPath.size) {
                if (cancelled) return Result(false, REASON_CANCELLED)
                // Навигационное действие — только при целостном оверлее.
                if (!awaitOverlayReadyOrPause()) return Result(false, "overlay_lost")
                // P4: на чужом окне не тапаем и не скроллим — один возврат в приложение шага,
                // не помогло — честный foreign_window (инвариант: робот взаимодействует
                // только с приложениями шага).
                if (isForeignWindowFor(step)) {
                    // Бюджет возврата — на ШАГ (claimForeignRelaunch), не на попытку:
                    // повтор шага не даёт второй relaunch entry.
                    val recovered = if (claimForeignRelaunch(step.id)) {
                        AppLog.w(
                            TAG,
                            "drill: foreign window for ${step.id} fg=${activePackage() ?: "-"} — relaunch entry"
                        )
                        StepDiagnostics.note(
                            step.id, "DRILL", "foreign_window_relaunch fg=${activePackage() ?: "-"}"
                        )
                        relaunchAppEntry(step)
                    } else {
                        false
                    }
                    if (!recovered) {
                        AppLog.w(
                            TAG,
                            "step ${step.id}: чужое окно — навигация остановлена (foreign_window)"
                        )
                        StepDiagnostics.note(step.id, "DRILL", "foreign_window fg=${activePackage() ?: "-"}")
                        drillFailure = FOREIGN_WINDOW
                        break
                    }
                }
                // Цель могла открыться, пока бурение ещё шло: welcome-стена первого
                // запуска приложения уходит сама, а целевой экран дорисовывается позже
                // (прогон rmuybnsfu, carousel) — бурить уже открытый экран вредно.
                if (onTargetScreen(step)) {
                    AppLog.i(TAG, "drill: target screen reached before level $levelIndex for ${step.id}")
                    StepDiagnostics.note(step.id, "DRILL", "target_reached_before_level level=$levelIndex")
                    break
                }
                var levelOk = drillIntoLevel(step, levelIndex, mergedDrillPath[levelIndex])
                // Последний уровень: drill считает переход состоявшимся по смене экрана, но
                // цель могла не открыться — тап пришёлся по переехавшей строке анимируемого
                // списка MIUI (откат carousel 25.10: экран «Блокировка экрана», строка
                // «Карусель обоев» на месте, цели нет, extras ушли в чужой экран →
                // screen_not_reached). Повтор один и не отменяет засчитанный переход.
                if (shouldRetryLastLevel(
                        levelOk = levelOk,
                        isLastLevel = levelIndex == mergedDrillPath.lastIndex,
                        targetPresent = onTargetScreen(step) || screenHasAny(verifyTexts),
                        levelStillVisible = screenHasAny(mergedDrillPath[levelIndex])
                    )
                ) {
                    AppLog.w(
                        TAG,
                        "drill: level '${mergedDrillPath[levelIndex].firstOrNull()}' did not " +
                            "open the target for ${step.id} — retry level"
                    )
                    StepDiagnostics.note(step.id, "DRILL", "last_level_retry level=$levelIndex")
                    drillIntoLevel(step, levelIndex, mergedDrillPath[levelIndex])
                }
                if (!levelOk) {
                    // Поверх навигации мог встать диалог (runtime-permission целевого
                    // приложения: Mi Браузер уперся в «Разрешить доступ к фото…»,
                    // прогон rmua2sd7x): закрываем его и повторяем уровень.
                    for (retry in 1..DRILL_CONSENT_RETRIES) {
                        var progressed = handleConsentWalls(step) > 0
                        // MIUI-interstitial (Темы/GetApps: 2ГИС) кнопки закрытия в дереве
                        // не имеет — классификатор диалогов его не ведёт, закрываем BACK.
                        if (!progressed && !isForeignWindowFor(step)) {
                            progressed = ConsentWallHandler.dismissVideoAdsUntilSettled(
                                service, step.id
                            ) > 0
                        }
                        if (!progressed) break
                        delay(UI_SETTLE_DELAY_MS)
                        levelOk = drillIntoLevel(step, levelIndex, mergedDrillPath[levelIndex])
                        if (levelOk) break
                    }
                }
                if (!levelOk) {
                    // Последний шанс: целевой экран мог дорисоваться, пока уровень
                    // бурился (carousel, прогон rmuybnsfu: drill_failed на уже
                    // открытой цели — маркеры и тумблер были на экране).
                    // Ожидание — ОДИН раз на шаг и только с резервом бюджета на тумблер:
                    // иначе 3 c на каждом уровне съедают бюджет (карусель: 20 c, маршрут
                    // 4 уровня) и шаг падает budget_exhausted вместо честного drill_failed.
                    val graceMs = targetGraceBudgetMs()
                    val appeared = !targetGraceSpent && graceMs > 0 && run {
                        targetGraceSpent = true
                        waitFor(
                            stepId = step.id,
                            reason = WAIT_UI_SETTLE,
                            timeoutMs = graceMs,
                            pollMs = WAIT_POLL_MS
                        ) { onTargetScreen(step) }
                    }
                    if (appeared) {
                        AppLog.i(
                            TAG,
                            "drill: target appeared after level $levelIndex failure for ${step.id}"
                        )
                        StepDiagnostics.note(
                            step.id, "DRILL", "target_reached_after_level_fail level=$levelIndex"
                        )
                        break
                    }
                    drillFailure = "drill_failed"
                    break
                }
                delay(UI_SETTLE_DELAY_MS)
                // Диалоги могут появиться после любого навигационного действия.
                handleConsentWalls(step)
                // Целевой экран может быть достигнут раньше конца маршрута: Музыка —
                // ☰ → «Настройки» открывает экран сразу с тумблерами, а уровень
                // «Расширенные настройки» на этой версии отсутствует (дамп owner_03:
                // заголовок «Аккаунт и настройки»), прежний код падал drill_failed.
                if (onTargetScreen(step)) {
                    AppLog.i(TAG, "drill: target screen reached at level $levelIndex for ${step.id}")
                    StepDiagnostics.note(step.id, "DRILL", "target_reached level=$levelIndex")
                    break
                }
            }
        } else if (mergedDrillPath.isNotEmpty()) {
            AppLog.i(TAG, "drill skipped: already on target screen for ${step.id}")
        }

        // CLEAR_DATA_DECLINE — отдельный сценарий: очистка данных приложения
        // и отклонение приветственного экрана (Проводник и подобные).
        // CONTROL варианта ОС переопределяет legacy-тип шага (Проводник: основной путь —
        // тумблер «Получать рекомендации», CLEAR_DATA остаётся фолбэком варианта).
        if (step.actionType == SimpleSteps.ActionType.CLEAR_DATA_DECLINE &&
            SemanticCatalog.variantControl(step.id) != SemanticCatalog.ActionType.TOGGLE
        ) {
            return executeClearDataDecline(step)
        }

        // notif_*: экран уведомлений приложения подтверждается ДО тумблера. На чужом экране
        // (неоткрывшийся интент) ключевые слова шага встречаются в другом месте, и по
        // ошибке тумблится, например, «Показывать уведомления полностью» экрана блокировки.
        if (notifStep && !verifyNotifEntry(step, notifTarget, verifyTexts)) {
            return Result(false, NOT_APPLICABLE)
        }

        // D7 (прогон rmvgvhbzu): последний уровень маршрута не найден, но целевая строка может
        // жить на предыдущем экране ниже сгиба (плеер: третий уровень «Расширенные настройки»
        // есть не во всех версиях). Ограниченный скролл-поиск снимает drill-провал, если цель
        // нашлась: уровень маршрута необязателен.
        var drillFailureResolved = drillFailure
        if (drillFailure != null && lastDrillLevelNotFound && drillFailure != FOREIGN_WINDOW &&
            scrollUntilScreenHasAny(verifyTexts) && targetRowConfirmed(step, verifyTexts)
        ) {
            AppLog.i(
                TAG,
                "step ${step.id}: цель найдена скроллом — уровень маршрута необязателен"
            )
            StepDiagnostics.note(step.id, "APPLICABILITY", "target_found_by_scroll")
            drillFailureResolved = null
        }
        val result = if (drillFailureResolved != null) {
            if (drillFailure == FOREIGN_WINDOW) {
                // P4: дрил остановлен на чужом окне без единого действия по чужому приложению.
                AppLog.w(TAG, "step ${step.id}: чужое окно — шаг остановлен (foreign_window)")
                StepDiagnostics.note(
                    step.id, "APPLICABILITY", "foreign_window fg=${activePackage() ?: "-"}"
                )
                Result(false, FOREIGN_WINDOW)
            } else if (isForeignScreenForSettingsStep(step, resolvedPkg)) {
                AppLog.w(TAG, "step ${step.id}: экран другого приложения — шаг неприменим")
                StepDiagnostics.note(
                    step.id, "APPLICABILITY",
                    "foreign_screen fg=${activePackage() ?: "-"} route=${mergedDrillPath.size}"
                )
                Result(false, NOT_APPLICABLE)
            } else if (lastDrillLevelNotFound &&
                // Экран занят рекламой (Темы: интерстишл 2ГИС) — это не «экрана нет»:
                // честный drill_failed вместо ложного not_applicable.
                !ConsentWallHandler.isAdScreenNow(service) &&
                if (isAppStep) {
                    activePackage().equals(resolvedPkg, ignoreCase = true)
                } else {
                    // Settings-шаг: уровень маршрута отсутствует на экране Настроек И
                    // целевых строк шага нет вовсе (google_diagnostics: раздела
                    // «Использование и диагностика» на этой прошивке нет) — честное
                    // «неприменимо» вместо FAIL.
                    !onTargetScreen(step) && !screenHasAny(verifyTexts)
                }
            ) {
                // Приложение шага открыто, но строки последнего уровня маршрута на его
                // экранах нет вовсе (GetApps 20.4.5: в «Настройках» нет раздела
                // «Конфиденциальность») — настройки на этой версии нет: честное
                // «неприменимо» вместо FAIL (инвариант: отчёт не должен врать).
                AppLog.w(TAG, "step ${step.id}: уровень маршрута отсутствует у цели — шаг неприменим")
                StepDiagnostics.note(
                    step.id, "APPLICABILITY",
                    "drill_level_absent fg=${activePackage() ?: "-"} route=${mergedDrillPath.size}"
                )
                Result(false, NOT_APPLICABLE)
            } else {
                // Транзиентное окно-тост (1–2 с) не решает судьбу шага: ждём возврата
                // нормального окна (прогон rmuyfjtvk: снимок filemanager поймал тост
                // «Нажмите, чтобы переключиться между внутренней памятью и SD-картой»).
                if (isTinyActiveWindow()) {
                    waitFor(
                        stepId = step.id,
                        reason = WAIT_UI_SETTLE,
                        timeoutMs = UI_SETTLE_DELAY_MS,
                        pollMs = WAIT_POLL_FAST_MS
                    ) { !isTinyActiveWindow() }
                }
                Result(false, drillFailure)
            }
        } else {
            // Цели варианта, обязанные отработать ДО главного тумблера: на MIUI 13 строка
            // «Обновлять через мобильный интернет» исчезает, как только карусель выключена
            // (дамп carousel_optout_wait), и после главного тумблера её уже нет.
            runPreMainExtras(step)
            // Доп. цели с `back` могут увести из приложения в системные Настройки: главный
            // тумблер тогда ищем не там (прогон 23–24.10, carousel в откате). Проверка экрана —
            // обязательная: совпали маркеры — ничего не делаем.
            if (reverseCtx != null && SemanticCatalog.extraTargetsBeforeMain(step.id).isNotEmpty()) {
                when (ReverseExtras.extraReanchorAction(onTargetScreen(step), isForegroundStepPackage(step))) {
                    ExtraReanchorAction.NONE -> Unit
                    ExtraReanchorAction.REANCHOR -> {
                        AppLog.i(TAG, "extras left the step screen — one re-anchor step=${step.id}")
                        StepDiagnostics.note(step.id, "EXTRA", "reanchor")
                        reEnterStepRoot(step)
                    }
                    ExtraReanchorAction.SCREEN_NOT_REACHED -> {
                        AppLog.w(
                            TAG,
                            "extras left the step app: fg=${activePackage() ?: "-"} — screen_not_reached"
                        )
                        StepDiagnostics.note(
                            step.id, "EXTRA", "reanchor_foreign fg=${activePackage() ?: "-"}"
                        )
                        return Result(false, REVERSE_SCREEN_NOT_REACHED)
                    }
                }
            }
            findAndToggleSwitch(step)
        }
        // Фолбэк варианта (Проводник: основной путь через меню не найден → CLEAR_DATA_DECLINE).
        if (!result.success && result.reason in FALLBACK_REASONS) {
            // Прогрев объявлен каталогом, а маршрут/авто-навигация не нашли строку-цель:
            // один прогрев + повтор ДО фолбэк-действия варианта (оно деструктивно).
            warmUpRetry(step, routeScript)?.let { return it }
            fallbackAfterFailure(step)?.let { fallback ->
                canResumeSettings = false
                return fallback
            }
        }

        // П.6: Помечаем, что следующий шаг может переиспользовать окно
        canResumeSettings = result.success && step.id in SETTINGS_RESUMABLE_STEPS
        return result
    }

    // ─── Drill navigation ─────────────────────────────────────────────────
    /**
     * Сценарий CLEAR_DATA_DECLINE: очистить данные приложения и отклонить
     * приветственный экран при следующем запуске (Проводник и подобные).
     *
     * Основной результат определяется успехом очистки данных; отклонение
     * приветствия — best-effort и не влияет на статус шага.
     */
    // internal — для тестируемости (SimpleRunnerClearDataTest).
    internal suspend fun executeClearDataDecline(step: SimpleSteps.Step): Result {
        // Явно ждём экран сведений о приложении: на медленных устройствах кнопка
        // очистки может не успеть отрисоваться к моменту APP_LAUNCH_DELAY_MS.
        awaitScreen(
            listOf(
                "Очистить данные", "Clear data",
                "Очистить хранилище", "Clear storage",
                "Очистить", "Clear"
            ),
            timeoutMs = CONTENT_WAIT_MS
        )
        val root = service.rootInActiveWindow
        if (root == null) {
            AppLog.w(TAG, "CLEAR_DATA: нет активного окна (${step.id})")
            return Result(false, "no_active_window")
        }
        // 1. Кнопка очистки данных: сначала специфичная, затем общая.
        val specificClear = listOf(
            "Очистить данные", "Clear data",
            "Очистить хранилище", "Clear storage"
        )
        val genericClear = listOf("Очистить", "Clear")
        var clearNode = findClickableByText(root, specificClear)
            ?: findClickableByText(root, genericClear)

        // MIUI: на странице «О приложении» кнопок очистки может не быть — они
        // скрыты за пунктом «Память» (id am_storage_view на дампе прогона).
        if (clearNode == null) {
            recycleNode(root)
            val storageNode = findClickableByText(
                texts = listOf("Память", "Storage", "Хранилище", "Очистить")
            )
            if (storageNode != null) {
                val tappedStorage = tapNode(storageNode)
                recycleNode(storageNode)
                AppLog.i(TAG, "CLEAR_DATA: кнопка очистки не найдена, открываю «Память» ($tappedStorage)")
                if (tappedStorage) {
                    delay(UI_SETTLE_DELAY_MS)
                    val inner = service.rootInActiveWindow
                    if (inner != null) {
                        clearNode = findClickableByText(inner, specificClear)
                            ?: findClickableByText(inner, genericClear)
                        recycleNode(inner)
                    }
                }
            }
        } else {
            recycleNode(root)
        }
        if (clearNode == null) {
            // Фолбэк «очистить данные → Отмена на приветствии» — легаси-приём, а НЕ цель
            // шага: если недоступен и он (MIUI прячет кнопку очистки за «Память» или не
            // показывает вовсе), это не провал автоматизации — шаг честно неприменим
            // (прогон rmuikdldc: filemanager выдавал FAIL clear_button_not_found).
            AppLog.w(TAG, "CLEAR_DATA: кнопка очистки не найдена — fallback unavailable (${step.id})")
            StepDiagnostics.note(step.id, "APPLICABILITY", "clear_data_fallback_absent")
            return Result(false, NOT_APPLICABLE)
        }
        val tappedClear = tapNode(clearNode)
        recycleNode(clearNode)
        if (!tappedClear) return Result(false, "clear_button_tap_failed")
        delay(UI_SETTLE_DELAY_MS)

        // 2. Подтверждение очистки (возможен промежуточный экран + диалог).
        val confirmMarkers = (
            AdaptiveCatalog.mergeConfirmTexts(service, step.id, step.confirmTexts) +
                listOf("Очистить все данные", "Clear all data", "Очистить", "Clear", "OK")
            ).distinct()
        var confirmed = false
        repeat(2) {
            if (tapButtonByMarkers(confirmMarkers, CONFIRM_RETRY_MS)) {
                confirmed = true
                delay(UI_SETTLE_DELAY_MS)
            }
        }
        if (!confirmed) AppLog.w(TAG, "CLEAR_DATA: подтверждение не найдено (${step.id})")

        // 3. Best-effort: отклонить приветственный экран после сброса данных.
        declineWelcomeScreen(step)

        return Result(true, if (confirmed) "clear_data_done" else "clear_data_tapped")
    }

    /**
     * Best-effort: перезапускает приложение и отклоняет приветственный/промо-экран
     * кнопками «Отмена»/«Пропустить»/«Не сейчас». Не влияет на результат шага.
     */
    private suspend fun declineWelcomeScreen(step: SimpleSteps.Step) {
        val pkg = step.launchPackage ?: return
        if (!isInstalled(pkg)) return
        delay(400)
        try {
            service.startActivity(
                Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                    setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        } catch (e: Exception) {
            AppLog.w(TAG, "CLEAR_DATA: запуск $pkg не удался: ${e.message}")
            return
        }
        val declineMarkers = listOf(
            "Отмена", "Cancel", "Пропустить", "Skip", "Не сейчас", "Not now"
        )
        if (!tapButtonByMarkers(declineMarkers, CONTENT_WAIT_MS * 2)) {
            AppLog.w(TAG, "CLEAR_DATA: приветственный экран не отклонён (${step.id})")
        }
    }

    /**
     * Ждёт появления кликабельного узла с одним из маркеров и нажимает его.
     * В отличие от tapSystemDialogButton, не блокирует «OK»/«Отмена» —
     * в сценарии CLEAR_DATA_DECLINE эти кнопки являются целевыми.
     */
    private suspend fun tapButtonByMarkers(markers: List<String>, timeoutMs: Long): Boolean {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < timeoutMs) {
            if (cancelled) return false
            val node = findClickableByText(texts = markers)
            if (node != null) {
                val tapped = tapNode(node)
                recycleNode(node)
                return tapped
            }
            delay(250)
        }
        return false
    }

    /**
     * Навигация по одному уровню маршрута с ПРОВЕРКОЙ результата.
     *
     * Проверка идёт по «эффективному» маршруту (вариант ОС или legacy) и только по
     * пригодным для поиска текстам: прежний `firstOrNull()` брал первый элемент
     * уровня, а у уровней-меню («⚙️/Настройки») им оказывался иконочный или пустой
     * текст — `awaitScreen` гарантированно падал, и шаг завершался `drill_failed`
     * без единой строки в логе (прогон rmu8qhjhi: browser_sys, mivideo, security_sys,
     * cleaner, downloads).
     */
    // internal — для тестируемости (SimpleRunnerDrillTest).
    internal suspend fun drillIntoLevel(
        step: SimpleSteps.Step,
        levelIndex: Int,
        levelTexts: List<String>,
        path: List<List<String>> = emptyList()
    ): Boolean {
        // P4: чужое окно — ни одного тапа и ни одной прокрутки по нему. Проверка здесь, а не
        // только в цикле дрила: drillIntoLevel зовут и повторные попытки уровня.
        if (isForeignWindowFor(step)) {
            AppLog.w(
                TAG,
                "drill: уровень '${levelTexts.firstOrNull()}' пропущен — чужое окно " +
                    "'${activePackage() ?: "-"}' для ${step.id}"
            )
            return false
        }
        val root = service.rootInActiveWindow ?: return false
        val screenText = collectAllText(root)
        recycleNode(root)

        val effectivePath = path.ifEmpty {
            AdaptiveCatalog.mergeDrillPath(service, step.id, step.drillPath)
        }
        val nextTexts = nextLevelVerificationTexts(effectivePath, levelIndex + 1)

        // Уровень-меню (/⚙/«Ещё»/«Дополнительно») открывается структурным поиском
        // overflow, в том числе по contentDescription, и ПРОВЕРЯЕТСЯ по пунктам меню:
        // прежний возврат true сразу после тапа продолжал маршрут с закрытого меню.
        if (isMenuLevel(levelTexts)) {
            var tapPoint: Pair<Int, Int>? = null
            // Подпись экрана ДО тапа: меню считается открытым только при её смене. Следующий
            // пункт может уже быть на текущем экране (Музыка: «Настройки» в главном списке), и
            // проверка «текст виден» пропускала уровень с НЕОТКРЫТЫМ меню — дальше drill бил по
            // ложному узлу и шаг падал drill_failed (прогон 23–24.10, music_sys в откате).
            val beforeMenuText = currentScreenText()
            if (!findAndTapOverflow(levelTexts, { x, y -> tapPoint = x to y })) return false
            if (nextTexts.isEmpty() || (awaitScreen(nextTexts) && screenChangedSince(beforeMenuText))) {
                return true
            }
            // Повтор узлового тапа: первый ACTION_CLICK по кнопке шапки MIUI иногда проглатывает
            // (прогон 23–24.10, music_sys: меню не открылось с первого раза, и drill ушёл в
            // ложный узел «Настройки» на главном экране). Повтор — один.
            if (findAndTapOverflow(levelTexts) && nextTexts.isNotEmpty() &&
                awaitScreen(nextTexts) && screenChangedSince(beforeMenuText)
            ) {
                return true
            }
            // Уровень-меню открывает список, а следующий пункт бывает НИЖЕ сгиба (Mi Браузер:
            // «Дополнительные настройки» лежат в разделе «Прочее» под лентой настроек — прогон
            // rmuef7nbf: awaitScreen пункт не видел, drill уходил в слепые тапы по позиции,
            // которые открыли чужое приложение). Прокрутку пробуем только на экране со
            // списком: на поповере прокручивать нечего.
            if (hasScrollableScreen() && scrollUntilScreenHasAny(nextTexts) &&
                screenChangedSince(beforeMenuText)
            ) {
                return true
            }
            // MIUI не всегда реагирует на ACTION_CLICK: шестерёнка Mi Браузера открывает
            // настройки только тапом по центру узла (проверено на устройстве), а слепой тап
            // угла уходил в голосовой ввод (прогоны rmuef7nbf, rmuei6lp7).
            tapPoint?.let { (x, y) ->
                if (tapAt(x, y)) {
                    delay(UI_SETTLE_DELAY_MS)
                    if (nextTexts.isEmpty() || (awaitScreen(nextTexts) && screenChangedSince(beforeMenuText))) {
                        return true
                    }
                    if (hasScrollableScreen() && scrollUntilScreenHasAny(nextTexts) &&
                        screenChangedSince(beforeMenuText)
                    ) {
                        return true
                    }
                }
            }
            val packageBeforeGesture = activePackage()
            if (performOverflowGesture(packageBeforeGesture) && awaitScreen(nextTexts)) return true
            AppLog.w(TAG, "drill: меню открыто, но '${nextTexts.first()}' не видно")
            return false
        }

        // Уже пройденный уровень: подпись уровня и следующий уровень видны одновременно
        // (sys_recommendations: экран «Приложения» открыт интентом — «Приложения» в
        // заголовке, «Все приложения» строкой ниже; повторный тап по одноимённому ряду
        // уводит на другой экран и ломает маршрут).
        // Только для ПЕРВОГО уровня: дальше подпись уровня может совпасть с пунктом уже
        // открытого меню — downloads: «Настройки» внутри overflow-меню ⋮ считалось
        // пройденным, тап не делался и шаг падал switch_not_found (прогон rmubgvwm5).
        if (levelIndex == 0 && nextTexts.isNotEmpty() &&
            screenHasAny(levelTexts) && screenHasAny(nextTexts)
        ) {
            AppLog.i(TAG, "drill: уровень '${levelTexts.firstOrNull()}' уже пройден")
            return true
        }

        val candidates = levelCandidates(levelTexts, abort = { onTargetScreen(step) })

        if (candidates.isEmpty()) {
            // Уровень отсутствует на экране вовсе (GetApps: раздела «Конфиденциальность»
            // в нативных настройках 20.4.5 нет) — признак неприменимости, а не сбоя тапа.
            lastDrillLevelNotFound = true
            AppLog.w(
                TAG,
                "Drill level '${levelTexts.firstOrNull()}' not found, screen=[${screenText.take(120)}]"
            )
            return false
        }
        lastDrillLevelNotFound = false

        // Перебор совпавших узлов уровня: на экране бывает НЕСКОЛЬКО подписей «Настройки»,
        // и первая ведёт не туда (GetApps: профиль → нативные настройки магазина вместо
        // «гайки» с экраном «Конфиденциальность» → шаг падал drill_failed, прогон rmua2sd7x).
        var attempt = 0
        for (candidate in candidates) {
            attempt++
            if (attempt > 1 && !returnToDrillBase(screenText)) break
            val rect = Rect().also { candidate.getBoundsInScreen(it) }
            val nodeId = candidate.viewIdResourceName ?: ""
            val nodeBounds = "[${rect.left},${rect.top},${rect.right},${rect.bottom}]"
            // Цель тапа может переехать: узел без resource-id привязан к координатам/тексту, и
            // после открытия дроуэра/меню повтор по кэшированному узлу бьёт в пустоту (прогон
            // rmvseehl4: music_sys — `retry_same_node id=` ×2, экран не менялся).
            var target = candidate
            var targetRect = rect
            // Один и тот же узел пробуется повторами (те же bounds/id), и только после
            // исчерпания повторов берётся следующий кандидат: иначе «ретрай» уходит на
            // соседний элемент — прогон rmumuqr53: повтор ударил по action_tabs и открыл
            // диалог «Закрытие всех вкладок» вместо настроек.
            var landed = false
            for (retry in 0..DRILL_NODE_RETRIES) {
                if (cancelled) return false
                if (retry > 0) {
                    AppLog.i(
                        TAG,
                        "drill: retry same node $retry/$DRILL_NODE_RETRIES id=$nodeId bounds=$nodeBounds"
                    )
                    StepDiagnostics.note(step.id, "DRILL", "retry_same_node id=$nodeId retry=$retry")
                }
                // Пустой resource-id → узел перечитывается перед повтором (re-anchor по bounds):
                // непустой id переживает смену экрана, повтор идёт по кэшированному узлу.
                if (needsReanchorBeforeRetry(retry, nodeId)) {
                    val revived = run {
                        val root = service.rootInActiveWindow ?: return@run null
                        val found = NodeTree.findAllInTree(root, predicate = { n ->
                            val r = Rect().also { n.getBoundsInScreen(it) }
                            r == targetRect
                        })
                        val first = found.firstOrNull()
                        found.forEach { n -> if (n !== first) recycleNode(n) }
                        recycleNode(root)
                        first
                    }
                    if (revived != null) {
                        if (target !== candidate) recycleNode(target)
                        target = revived
                        targetRect = Rect().also { target.getBoundsInScreen(it) }
                        AppLog.i(
                            TAG,
                            "drill: re-anchor node id= bounds=$nodeBounds step=${step.id}"
                        )
                        StepDiagnostics.note(step.id, "DRILL", "reanchor_node bounds=$nodeBounds")
                    }
                }
                // База для проверки «экран сменился» — текст НЕПОСРЕДСТВЕННО перед тапом:
                // screenText снят до прокруток поиска кандидатов, и один только скролл давал
                // ложное «уровень пройден» (ux_program: прокрутили главный список Настроек
                // вместо тапа, шаг ушёл искать тумблер и падал switch_not_found, прогон rmubgvwm5).
                val beforeTapText = currentScreenText()
                val tapped = tapNode(target)
                if (tapped && levelLanded(step.id, nextTexts, beforeTapText)) {
                    landed = true
                    break
                }
                if (tapAt(targetRect.centerX(), targetRect.centerY())) {
                    // Отдельная пауза не нужна: [levelLanded] сам опрашивает переход
                    // (следующий уровень ИЛИ смена экрана) до [DRILL_LANDED_WAIT_MS].
                    if (levelLanded(step.id, nextTexts, beforeTapText)) {
                        landed = true
                        break
                    }
                }
            }
            if (target !== candidate) recycleNode(target)
            recycleNode(candidate)
            if (landed) return true
        }
        AppLog.w(
            TAG,
            "drill: '${levelTexts.firstOrNull()}' not passed after $attempt attempt(s) " +
                "(screen=[${screenText.take(80)}])"
        )
        return false
    }

    /**
     * Нужен ли повтор последнего уровня drill: переход засчитан, но цель шага на экране
     * отсутствует, а подпись уровня всё ещё видна — значит, экран не сменился и тап пришёлся
     * по переехавшей строке. Для не-последних уровней повтора нет: там переход проверяет
     * [levelLanded] по следующему уровню. Право на повтор одноразовое на исполнение шага
     * ([claimLastLevelRetry]): второго повтора нет — провал остаётся честным
     * `screen_not_reached`. internal — для тестов.
     */
    internal fun shouldRetryLastLevel(
        levelOk: Boolean,
        isLastLevel: Boolean,
        targetPresent: Boolean,
        levelStillVisible: Boolean
    ): Boolean =
        levelOk && isLastLevel && !targetPresent && levelStillVisible && claimLastLevelRetry()

    /**
     * Право на повтор последнего уровня drill: одно на ИСПОЛНЕНИЕ шага.
     *
     * Сброс — в [onStepExecutionStart] (новое исполнение шага, форвард или откат). Второй
     * вызов всегда `false`: повтор после провала цели обязан быть единственным, иначе
     * `screen_not_reached` превращается в вечное бурение. internal — для тестов.
     */
    private var lastLevelRetryClaimed = false

    internal fun claimLastLevelRetry(): Boolean {
        if (lastLevelRetryClaimed) return false
        lastLevelRetryClaimed = true
        return true
    }

    /**
     * Нужен ли re-anchor узла перед повтором дрели: только при ПУСТОМ resource-id — такой узел
     * привязан к координатам/тексту и переезжает при открытии дроуэра/меню (прогон rmvseehl4:
     * music_sys — `retry_same_node id=` ×2 по неизменному экрану). Непустой id переживает смену
     * экрана, поэтому перечитывание дерева было бы лишним. internal — для тестов.
     */
    internal fun needsReanchorBeforeRetry(retry: Int, nodeId: String): Boolean =
        retry > 0 && nodeId.isEmpty()

    /**
     * Уровень пройден: виден следующий уровень ЛИБО экран фактически сменился.
     *
     * Оба признака проверяются В ОДНОМ опросе: раньше сначала полностью выжидался
     * следующий уровень (до 3 с), и только после этого проверялась смена экрана —
     * переход, отрисовавшийся без текстов уровня (пункт ниже сгиба), ждал впустую
     * (Mi Браузер, прогон rmuef7nbf).
     */
    private suspend fun levelLanded(
        stepId: String,
        nextTexts: List<String>,
        baseScreenText: String
    ): Boolean = waitFor(
        stepId = stepId,
        reason = WAIT_UI_SETTLE,
        timeoutMs = DRILL_LANDED_WAIT_MS,
        pollMs = WAIT_POLL_MS
    ) {
        if (nextTexts.isNotEmpty() && screenHasAny(nextTexts)) return@waitFor true
        screenChangedSince(baseScreenText)
    }

    /**
     * Кандидаты-узлы уровня: первый — обычным путём (scroll-until-found и
     * горизонтальный скролл), затем остальные совпавшие кликабельные подписи.
     */
    private suspend fun levelCandidates(
        levelTexts: List<String>,
        abort: (() -> Boolean)? = null
    ): List<AccessibilityNodeInfo> {
        val primary = findClickableByTextWithScroll(
            levelTexts,
            attempts = DRILL_SCROLL_TRIES,
            logLabel = levelTexts.firstOrNull { it.isNotBlank() },
            abort = abort
        ) ?: if (abort?.invoke() == true) null else findAfterHorizontalScroll(levelTexts)
        val root = service.rootInActiveWindow ?: return listOfNotNull(primary)
        val predicate: (AccessibilityNodeInfo) -> Boolean = { node ->
            node.isClickable && NodeTree.matchesAny(node, levelTexts)
        }
        val all = NodeTree.findAllInTree(root = root, predicate = predicate).toMutableList()
        recycleNode(root)
        // Пункты меню MIUI живут в отдельном popup-окне (ShareMe «Ещё» → «О приложении»):
        // без этой оси уровень не проходил (прогон 23–24.10).
        for (popup in popupRoots(root.packageName?.toString())) {
            all.addAll(NodeTree.findAllInTree(root = popup, predicate = predicate))
            recycleNode(popup)
        }
        val result = ArrayList<AccessibilityNodeInfo>(DRILL_LEVEL_ATTEMPTS)
        if (primary != null) result.add(primary)
        for (node in all) {
            if (result.size >= DRILL_LEVEL_ATTEMPTS) { recycleNode(node); continue }
            if (result.none { it === node || it == node }) result.add(node) else recycleNode(node)
        }
        return result
    }

    /** Возврат на исходный экран уровня после неудачной попытки альтернативного узла. */
    private suspend fun returnToDrillBase(baseScreenText: String): Boolean {
        if (!screenChangedSince(baseScreenText)) return true
        AppLog.i(TAG, "drill: возврат назад после альтернативного узла уровня")
        pressBack()
        delay(UI_SETTLE_DELAY_MS)
        return !screenChangedSince(baseScreenText)
    }

    private suspend fun pressBack() {
        runCatching { service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) }
    }

    /** Экран изменился с момента снятия подписи [before] (для подтверждения уровня). */
    private fun screenChangedSince(before: String): Boolean {
        val now = currentScreenText()
        return now.isNotBlank() && now != before
    }

    /**
     * Узел целиком внутри рабочего окна: тап по краю/под навбаром эффекта не даёт.
     * Нижний отступ — [bottomTapMarginPx]: строка у самой нижней кромки окна (Mi Видео:
     * тумблер «Онлайн-рекомендации» с видимой высотой 27 px из ~100) тапается в область
     * жестов, и переключение не применяется (прогон rmuyfjtvk). Отступ считается от
     * фактической высоты навбара и плотности, а не фиксированными пикселями.
     * internal — для тестируемости (SimpleRunnerRouteTest).
     */
    internal fun isFullyVisible(node: AccessibilityNodeInfo): Boolean {
        val rect = Rect().also { node.getBoundsInScreen(it) }
        if (rect.width() <= 0 || rect.height() <= 0) return false
        val root = service.rootInActiveWindow ?: return false
        val window = Rect().also { root.getBoundsInScreen(it) }
        recycleNode(root)
        if (window.width() <= 0 || window.height() <= 0) return false
        val bottomMargin = bottomTapMarginPx(window.height())
        return rect.left >= window.left && rect.right <= window.right &&
            rect.top >= window.top &&
            rect.bottom <= window.bottom - bottomMargin
    }

    /**
     * Высота нижней жест-зоны окна в px: фактическая высота навбара, если система её отдаёт,
     * иначе [WINDOW_TAP_BOTTOM_MARGIN_DP] × плотность. Проверка на устройстве с другим DPI
     * покажет, какой путь сработал: в логе — `switch: scroll to off-screen row`.
     */
    private fun bottomTapMarginPx(windowHeight: Int): Int {
        val base = navBarHeightPx().takeIf { it > 0 } ?: dpToPx(WINDOW_TAP_BOTTOM_MARGIN_DP)
        return clampBottomTapMargin(base, windowHeight)
    }

    /** Высота системного навбара (`android:navigation_bar_height`); 0 — неизвестна. */
    private fun navBarHeightPx(): Int = runCatching {
        val res = service.resources
        val id = res.getIdentifier("navigation_bar_height", "dimen", "android")
        if (id > 0) res.getDimensionPixelSize(id) else 0
    }.getOrDefault(0)

    private fun dpToPx(dp: Int): Int {
        // Плотность недоступна (нет ресурсов у сервиса — тестовый/битый контекст): считаем
        // как mdpi, чтобы отступ остался ненулевым, а шаг не падал на NPE.
        val density = runCatching { service.resources.displayMetrics.density }.getOrDefault(1f)
        return (dp * (if (density > 0f) density else 1f)).toInt()
    }

    /**
     * Ограничивает нижний отступ разумными рамками. Слишком большой отступ объявил бы «не
     * видимой» любую нижнюю строку и зациклил прокрутку, нулевой — вернул бы тапы в жест-зону
     * навбара. При вырожденно малом окне побеждает верхняя граница. internal — для тестов.
     */
    internal fun clampBottomTapMargin(basePx: Int, windowHeight: Int): Int {
        val floorPx = dpToPx(WINDOW_TAP_BOTTOM_MARGIN_MIN_DP).coerceAtLeast(1)
        val value = basePx.coerceAtLeast(floorPx)
        if (windowHeight <= 0) return value
        val capPx = (windowHeight / WINDOW_TAP_BOTTOM_MARGIN_MAX_FRACTION).coerceAtLeast(1)
        return value.coerceIn(1, capPx)
    }

    /**
     * Тексты уровня, которые годятся как маркер экрана: иконочные (⋮/⚙️) и пустые
     * отбрасываются — иначе проверка ждёт текст, которого на экране не бывает.
     */
    internal fun nextLevelVerificationTexts(path: List<List<String>>, fromIndex: Int): List<String> =
        path.getOrNull(fromIndex).orEmpty().filter { isVerifiableText(it) }

    /** Текст годится как маркер: содержит буквы/цифры (не иконочный глиф без подписи). */
    internal fun isVerifiableText(text: String): Boolean =
        text.trim().replace(EMOJI_VARIATION_SELECTOR, "").any { it.isLetterOrDigit() }

    /** Уровень-меню: подпись overflow-кнопки MIUI (⋮/⚙/«Ещё»/«Дополнительно») или иконка. */
    internal fun isMenuLevel(levelTexts: List<String>): Boolean =
        levelTexts.any { text ->
            val t = text.trim().replace(EMOJI_VARIATION_SELECTOR, "")
            t.isEmpty() ||
                MENU_LEVEL_TEXTS.any { it.replace(EMOJI_VARIATION_SELECTOR, "") == t }
        }

    /** Текст уровня — только символ-иконка (шестерёнка/три точки/гамбургер), без слов. */
    private fun isGlyphOnly(text: String): Boolean {
        val t = text.replace(EMOJI_VARIATION_SELECTOR, "").trim()
        return t.isNotEmpty() && t.none { it.isLetterOrDigit() || it.isWhitespace() }
    }

    /** Есть ли хоть один из текстов где-нибудь на текущем экране (включая popup-окна). */
    private fun screenHasAny(texts: List<String>): Boolean {
        val screenText = currentScreenText()
        if (screenText.isBlank()) return false
        return texts.any { text ->
            text.isNotBlank() && TextMatcher.normalizedContains(screenText, text)
        }
    }

    // ─── Готовность приложения (после запуска и перед бурением) ───────────

    /**
     * Ждёт появления целевого пакета в foreground с непустым деревом.
     *
     * Единственное состояние, в котором приложение шага считается готовым к
     * навигации; иначе раннер пробует следующий интент. Прежние жёсткие 2 c
     * объявляли «App not ready» даже поднимающемуся приложению (GetApps: холодный
     * старт ~4 c). Опрос с ранним выходом: как только пакет поднялся — идём дальше,
     * пустое окно не выжидается.
     */
    private suspend fun awaitForegroundApp(
        stepId: String,
        targetPkg: String?,
        timeoutMs: Long
    ): Boolean {
        if (targetPkg == null) return false
        var lastFg: String? = null
        var lastTree = false
        val hit = waitFor(
            stepId = stepId,
            reason = WAIT_APP_ENTRY,
            timeoutMs = timeoutMs,
            pollMs = APP_READY_POLL_MS
        ) {
            val root = service.rootInActiveWindow
            val fg = root?.packageName?.toString()
            val hasTree = root != null && root.childCount > 0
            recycleNode(root)
            lastFg = fg
            lastTree = hasTree
            fg == targetPkg && hasTree
        }
        if (!hit) {
            AppLog.w(
                TAG,
                "App not ready after ${timeoutMs}ms: fg=$lastFg target=$targetPkg tree=$lastTree, retrying"
            )
        }
        return hit
    }

    /**
     * Ждёт готовности экрана приложения по подписям первого уровня маршрута.
     *
     * Опрос, а не слепая пауза: как только уровень виден, бурение идёт сразу.
     * Исчерпание бюджета не фатально — бурение продолжается как раньше (честный
     * `drill_failed`), но факт ожидания виден в логе и диагностике.
     * Resume (startLevel>0) ожидания не требует: экран уже подтверждён.
     *
     * Возврат на главную страницу через BACK пробовали (Mi Браузер открывается
     * контентной лентой без нижней навигации, прогон rmueihkd3) и **отвергли** по
     * устройству: на Mi Browser BACK открывает диалог «Очистить историю перед
     * выходом?», уровня не даёт и оставляет шаг в модальном состоянии (прогон
     * rmufufh56). «Профиль» на ленте недостижим — шаг остаётся честным
     * `not_applicable`; нужен маршрут через UI браузера (разведка экрана), а не BACK.
     */
    internal suspend fun awaitAppScreenReady(
        step: SimpleSteps.Step,
        path: List<List<String>>,
        timeoutMs: Long,
        startLevel: Int = 0,
        /** Пакет шага уже на переднем плане: уровень ждём коротким окном. */
        foreground: Boolean = false
    ): Boolean {
        if (startLevel > 0 || path.isEmpty()) return true
        // Маршрут/интент уже подтвердили целевой экран — уровень входа ждать не нужно
        // вовсе (прежние 4 с уходили впустую на уже готовом экране).
        if (onTargetScreen(step)) return true
        val levelTexts = nextLevelVerificationTexts(path, startLevel)
        val readyIds = SemanticCatalog.entryReadyIds(step.id)
        if (levelTexts.isEmpty() && readyIds.isEmpty()) return true
        // Готовность по КОНКРЕТНОМУ id (Mi Apps: `tab_container` — главная загрузилась):
        // не «сколько прошло времени», а «нужный экран на месте». Сплэш
        // (`web_view_lazy_load_wrapper`) условие не выполняет.
        if (readyIds.isNotEmpty() && awaitEntryReadyId(step.id, readyIds, timeoutMs)) return true
        if (levelTexts.isEmpty()) {
            // Стена согласия могла подняться уже после старта входа: последняя проверка
            // перед слепым бурением. Прогон rmvimewq4 (music_sys): стена ещё висела, drill
            // ушёл в угловой fallback и тапнул «Выход».
            if (handleConsentWalls(step) > 0 && awaitEntryReadyId(step.id, readyIds, timeoutMs)) {
                return true
            }
            AppLog.w(TAG, "app entry: ready ids $readyIds not visible after ${timeoutMs}ms — drilling anyway")
            StepDiagnostics.note(step.id, "ENTRY", "reason=timeout ids=$readyIds")
            return false
        }
        val window = if (foreground) minOf(timeoutMs, APP_SCREEN_WAIT_FOREGROUND_MS) else timeoutMs
        if (awaitScreenTexts(step.id, levelTexts, window)) return true
        // Вторая попытка — после обработки стены: она закрывает экран, и маркер уровня
        // появляется только после согласия (прогон rmvimewq4, music_sys).
        if (handleConsentWalls(step) > 0 && awaitScreenTexts(step.id, levelTexts, window)) return true
        AppLog.w(
            TAG,
            "app entry: '${levelTexts.first()}' not visible after ${window}ms — drilling anyway"
        )
        StepDiagnostics.note(step.id, "ENTRY", "reason=timeout level=${levelTexts.first()}")
        return false
    }

    /** Активное окно принадлежит пакету шага (launch/required): признак «мы в нужном приложении». */
    private fun isForegroundStepPackage(step: SimpleSteps.Step): Boolean {
        val root = service.rootInActiveWindow ?: return false
        val pkg = root.packageName?.toString().orEmpty()
        recycleNode(root)
        return stepPackagesFor(step).any { pkg == it }
    }

    /**
     * Кандидаты повторного входа: интенты шага из кэша [DirectIntentNavigator] (уже отфильтрованы
     * по доступности: `resolveActivity` / `queryIntentActivities` / `getLaunchIntentForPackage`)
     * → launcher-интент пакета, только если он существует. Порядок и дедупликация —
     * [entryCandidateOrder].
     *
     * Пустой список = входить нечем (`entry_unresolved`): нерезолвящийся интент не запускается,
     * ни исключения, ни потраченной попытки. Раньше `step.intents.firstOrNull()` отдавал
     * MAIN/LAUNCHER, который падал в `No Activity found` — три попытки за 20 мс (rmvgvhbzu:
     * security_sys, downloads, shareme).
     *
     * Список мемоизируется на шаг: цикл входа спрашивает его на каждом обороте.
     *
     * Граница жизни мемо — шаг: слот сбрасывается на входе в шаг вместе с [lastReadSwitchState]
     * (см. `SimpleRunner.run`), поэтому внутри одного шага список один и тот же. Если когда-нибудь
     * понадобится пересобирать план ВНУТРИ шага, мемо останется от прежнего состава пакетов;
     * сейчас такого пути нет — план строится один раз на фазу шагов.
     */
    private fun reverseEntryCandidates(step: SimpleSteps.Step): List<Intent> {
        if (entryCandidatesStepId == step.id) return entryCandidatesCache
        // Вне шага (unit-тесты internal-функций) профиль не инициализирован: резолвить нечем —
        // пустой список безопаснее падения, повторный вход просто не выполняется.
        if (!::romProfile.isInitialized) return emptyList()
        val cached = runCatching {
            DirectIntentNavigator.buildIntentsForStep(service, step, step.launchPackage, romProfile)
        }.getOrElse {
            AppLog.w(TAG, "entry candidates for ${step.id}: intent build failed: ${it.message}")
            emptyList()
        }
        val launch = step.launchPackage?.let { pkg ->
            runCatching { service.packageManager.getLaunchIntentForPackage(pkg) }.getOrNull()
        }
        val result = entryCandidateOrder(cached, launch)
        entryCandidatesStepId = step.id
        entryCandidatesCache = result
        AppLog.i(
            TAG,
            "entry candidates for ${step.id}: total=${result.size} " +
                "cached=${cached.size} launch=${launch != null}"
        )
        return result
    }

    /**
     * Один повторный вход в приложение шага с ожиданием целевого окна: спасает шаг,
     * когда relaunch после стены согласия не поднял активность и автоматизация
     * искала тумблер в чужом окне (security_sys, прогон rmuwvcqiw).
     */
    private suspend fun retryEnterStep(step: SimpleSteps.Step): Boolean {
        // Нерезолвящийся интент не запускается вовсе: исключение стоит целой попытки, а ожидание
        // экрана после него бессмысленно (прогон rmvgvhbzu: 3 попытки за 20 мс).
        val intent = reverseEntryCandidates(step).firstOrNull()
        if (intent == null) {
            AppLog.w(TAG, "re-entry skipped for ${step.id}: no resolvable entry candidate")
            StepDiagnostics.note(step.id, "DRILL", "entry_unresolved candidates=0")
            return false
        }
        // Ждём пакет ЦЕЛИ ИНТЕНТА (resolveActivity), а не «любой пакет шага»: у
        // `settingsRoot()` = ACTION_SETTINGS нет ни component, ни package, и
        // `entryGatePackage` для него вернёт null — ожидание экрана тогда не подтверждалось.
        val targetPkg = intentTargetPackage(intent)
        return try {
            service.startActivity(intent)
            val ok = waitFor(
                stepId = step.id,
                reason = WAIT_APP_ENTRY,
                timeoutMs = APP_SCREEN_WAIT_MS,
                pollMs = WAIT_POLL_MS
            ) {
                if (targetPkg != null) activePackage().equals(targetPkg, ignoreCase = true)
                else isForegroundStepPackage(step)
            }
            if (ok) handleConsentWalls(step)
            ok
        } catch (e: Exception) {
            AppLog.w(TAG, "re-entry failed for ${step.id}: ${e.message}")
            false
        }
    }

    /**
     * Пакет активности, которой интент реально будет отдан ([PackageManager.resolveActivity]),
     * либо null (неявный интент без резолва). Явный component/`package` — уже не «цель
     * интента», а пожелание: MIUI умеет отдать запрос другой активности.
     */
    private fun intentTargetPackage(intent: Intent): String? = runCatching {
        service.packageManager.resolveActivity(intent, 0)?.activityInfo?.packageName
    }.getOrNull()

    /**
     * Возврат на КОРЕНЬ маршрута шага перед бурением из отката: сначала рабочий стол (в прогоне
     * с окном прогресса приложение поднимается только с него), затем повторный вход по интенту.
     * Один проход: повторы ограничены правилами канала отката.
     */
    private suspend fun reEnterStepRoot(step: SimpleSteps.Step): Boolean {
        if (needsHomeBeforeAppLaunch()) {
            resetToHome()
            delay(UI_SETTLE_DELAY_MS)
        }
        return retryEnterStep(step)
    }

/**
     * Прогрев внешнего экрана с повтором маршрута: выполняется ОДИН раз на шаг и только
     * если прогрев объявлен каталогом варианта (см. [SemanticCatalog.WarmUp]).
     *
     * Возвращает результат повтора — вызывающий обязан вернуть его как вердикт шага
     * (честный, даже если строка-цель так и не нашлась); null — прогрева не было
     * (не объявлен, бюджет шага исчерпан, отмена, лента не открылась, маршрут после
     * прогрева не подтвердился): тогда поведение шага остаётся прежним.
     */
    private suspend fun warmUpRetry(
        step: SimpleSteps.Step,
        routeScript: List<SemanticCatalog.RouteItem>
    ): Result? {
        val warmUp = SemanticCatalog.warmUp(step.id) ?: return null
        if (routeScript.isEmpty()) return null
        if (!claimWarmUp(step.id)) return null
        val budget = remainingBudgetMs()
        if (budget < WARMUP_BUDGET_MS / 2) {
            AppLog.w(TAG, "warmUp: skipped for ${step.id} — budget ${budget}ms")
            StepDiagnostics.note(step.id, "WARMUP", "skipped_no_budget left=$budget")
            return null
        }
        StepDiagnostics.note(step.id, "WARMUP", "start kind=${warmUp.kind}")
        if (!performWarmUp(step, warmUp)) {
            StepDiagnostics.note(step.id, "WARMUP", "failed kind=${warmUp.kind}")
            return null
        }
        if (!executeRouteScript(step, routeScript)) {
            StepDiagnostics.note(step.id, "WARMUP", "route_unconfirmed_after_warmup")
            return null
        }
        runPreMainExtras(step)
        val retry = findAndToggleSwitch(step)
        StepDiagnostics.note(step.id, "WARMUP", "retry ok=${retry.success} reason=${retry.reason}")
        AppLog.i(TAG, "warmUp: retry for ${step.id} -> success=${retry.success} reason=${retry.reason}")
        return retry
    }

    /**
     * Открывает и закрывает внешний экран-ленту: рабочий стол → горизонтальный свайп
     * (лента живёт слева от первой страницы) → ожидание появления по resource-id →
     * выдержка на догрузку карточек → возврат на рабочий стол. Каждый жест — под гейтом
     * целостности оверлея; отмена прогона прерывает прогрев.
     */
    private suspend fun performWarmUp(
        step: SimpleSteps.Step,
        warmUp: SemanticCatalog.WarmUp
    ): Boolean {
        if (warmUp.kind != WARMUP_KIND_HOME_FEED_SWIPE) {
            // Каталог объявил неизвестный способ: «как умеем» прогрело бы не тот экран.
            AppLog.w(TAG, "warmUp: unknown kind '${warmUp.kind}' for ${step.id}")
            StepDiagnostics.note(step.id, "WARMUP", "unknown_kind kind=${warmUp.kind}")
            return false
        }
        if (cancelled) return false
        if (!awaitOverlayReadyOrPause()) return false
        resetToHome()
        if (cancelled) return false
        if (!awaitOverlayReadyOrPause()) return false
        if (!swipeHomePage(forward = false)) {
            AppLog.w(TAG, "warmUp: swipe failed kind=${warmUp.kind} step=${step.id}")
            return false
        }
        val ids = warmUp.confirmIds.ifEmpty { APP_VAULT_ID_HINTS }
        var appeared = awaitFeedAppeared(step.id, ids, WARMUP_FEED_WAIT_MS)
        if (!appeared && !cancelled) {
            // После сброса лента строится при первом открытии: одного свайпа мало (дампы
            // fresh_appvault_feed.xml — окно лаунчера без строк ленты, fresh_appvault_feed2.xml —
            // «Рекомендуемое» на месте; прогоны rldnxnq9b/rmvimewq4/rmvjqdfrt — feed_appear
            // hit=false). Второй проход один: свайп → ожидание → маршрут повторяется выше.
            AppLog.i(TAG, "warmUp: feed not opened on first swipe — second pass step=${step.id}")
            StepDiagnostics.note(step.id, "WARMUP", "feed_second_swipe")
            if (!awaitOverlayReadyOrPause()) return false
            if (isAppVaultVisible(ids)) {
                // Лента открылась, но строки не подтвердились в первом окне: даём контенту
                // догрузиться, не уходя со страницы.
                appeared = awaitFeedAppeared(step.id, ids, WARMUP_FEED_WAIT_MS)
            } else if (swipeHomePage(forward = false)) {
                appeared = awaitFeedAppeared(step.id, ids, WARMUP_FEED_WAIT_MS)
            }
        }
        if (!appeared && !cancelled) {
            // HOME мог вернуть в ЯЩИК ПРИЛОЖЕНИЙ: POCO launcher помнит последнюю
            // поверхность, `isLauncherDesktop()` считает ящик рабочим столом, и свайп шёл
            // по drawer — ленты там нет (прогон 25.10: feed_appear hit=false ×2, шаг
            // appvault_services ушёл в low_confidence на экране ящика). BACK закрывает
            // ящик, затем тот же свайп к ленте повторяется один раз.
            AppLog.i(TAG, "warmUp: leaving launcher drawer and retrying swipe step=${step.id}")
            StepDiagnostics.note(step.id, "WARMUP", "drawer_exit_retry")
            if (!awaitOverlayReadyOrPause()) return false
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            delay(UI_SETTLE_DELAY_MS)
            if (!awaitOverlayReadyOrPause()) return false
            if (swipeHomePage(forward = false)) {
                appeared = awaitFeedAppeared(step.id, ids, WARMUP_FEED_WAIT_MS)
            }
        }
        // Контенту карточек нужно время: без выдержки список отдаётся без строки-цели.
        if (appeared) delay(warmUp.settleMs.coerceIn(0L, WARMUP_SETTLE_MAX_MS))
        if (cancelled) return false
        if (!awaitOverlayReadyOrPause()) return false
        swipeHomePage(forward = true)
        resetToHome()
        AppLog.i(TAG, "warmUp: ${warmUp.kind} done appeared=$appeared step=${step.id}")
        return appeared
    }
    /**
     * Появление ленты: опрос по resource-id с подтверждением чтений; строка `feed_appear`
     * в диагностике пишется на каждый проход (первый свайп и повтор после сброса).
     */
    private suspend fun awaitFeedAppeared(stepId: String, ids: List<String>, timeoutMs: Long): Boolean {
        val appeared = UiWait.until(
            timeoutMs = timeoutMs,
            pollMs = WAIT_POLL_FAST_MS,
            confirmations = WAIT_CONFIRM_READS,
            isCancelled = { cancelled }
        ) { isAppVaultVisible(ids) }.hit
        StepDiagnostics.note(
            stepId,
            "WARMUP",
            "feed_appear hit=$appeared ids=${ids.joinToString("|")}"
        )
        return appeared
    }

    /**
     * Ожидание узла готовности по resource-id (опрос с ранним выходом).
     */
    private suspend fun awaitEntryReadyId(
        stepId: String,
        ids: List<String>,
        timeoutMs: Long
    ): Boolean = waitFor(
        stepId = stepId,
        reason = WAIT_APP_ENTRY,
        timeoutMs = timeoutMs,
        pollMs = APP_READY_POLL_MS
    ) { screenHasId(ids) }

    /** На экране есть узел, чей resource-id заканчивается одним из [ids]. */
    private fun screenHasId(ids: List<String>): Boolean {
        if (ids.isEmpty()) return false
        val root = service.rootInActiveWindow ?: return false
        val found = NodeTree.findInTree(root, predicate = { node ->
            val id = node.viewIdResourceName ?: ""
            id.isNotEmpty() && ids.any { id.endsWith(it, ignoreCase = true) }
        }) != null
        recycleNode(root)
        return found
    }

    /** Опрос подписей уровня: время до появления видно в логе (готовность экрана приложения). */
    private suspend fun awaitScreenTexts(
        stepId: String,
        texts: List<String>,
        timeoutMs: Long
    ): Boolean {
        var visibleAfterMs = -1L
        val started = System.currentTimeMillis()
        val hit = waitFor(
            stepId = stepId,
            reason = WAIT_APP_ENTRY,
            timeoutMs = timeoutMs,
            pollMs = APP_READY_POLL_MS
        ) {
            val ok = screenHasAny(texts)
            if (ok && visibleAfterMs < 0) visibleAfterMs = System.currentTimeMillis() - started
            ok
        }
        if (hit) {
            AppLog.i(TAG, "app entry: level '${texts.first()}' visible after ~${visibleAfterMs}ms")
        }
        return hit
    }

    /** Повторный поиск узла после горизонтальной прокрутки: вкладка может быть за краем. */
    private suspend fun findAfterHorizontalScroll(texts: List<String>): AccessibilityNodeInfo? {
        if (!scrollRightOnce()) return null
        return findClickableByText(texts = texts)
    }

    /**
     * Индекс, с которого продолжать бурение:
     * - экран уже совпал с целью шага → путь исчерпан (бурение не нужно);
     * - экран совпал с текстами уровня N → начинаем с N (resume после сбоя);
     * - иначе — с начала.
     */
    internal fun resumeDrillIndex(step: SimpleSteps.Step, path: List<List<String>>): Int {
        val root = service.rootInActiveWindow ?: return 0
        // Заголовок тулбара — не уровень маршрута: прежний сбор текста ловил
        // «Конфиденциальность» из action_bar и resume уходил в середину пути
        // (ux_program, прогон rmu8lzcu9).
        val screenText = collectBodyText(root)
        recycleNode(root)
        if (screenText.isBlank()) return 0

        if (onTargetScreen(step)) return path.size

        for (levelIndex in path.indices) {
            if (path[levelIndex].any { TextMatcher.normalizedContains(screenText, it) }) return levelIndex
        }
        return 0
    }

    /** Экран уже совпал с целью шага: keyword-match И screenMarkers (как в resume). */
    internal fun onTargetScreen(step: SimpleSteps.Step): Boolean {
        val root = service.rootInActiveWindow ?: return false
        val screenText = collectBodyText(root)
        val targets = searchTextsFor(step)
        val textHit = targets.isNotEmpty() &&
            targets.any { TextMatcher.normalizedContains(screenText, it) }
        val markers = SemanticCatalog.screenMarkers(step.id)
        val markersHit = textHit &&
            (markers.isEmpty() || markers.any { TextMatcher.normalizedContains(screenText, it) })
        // TOGGLE-шаг подтверждается ТУМБЛЕРОМ у найденной строки: одноимённый заголовок
        // ленты/раздела принимался за целевой экран, уровень маршрута пропускался, и шаг
        // затем искал тумблер на чужом экране (music_sys → 20 с скроллов и timeout, 25.10).
        val switchHit = !markersHit || !isToggleStep(step) || hasSwitchRow(root, targets)
        recycleNode(root)
        if (markersHit && !switchHit) {
            AppLog.i(TAG, "target screen rejected: no switch row for '${step.id}'")
        }
        return markersHit && switchHit
    }

    /** Шаг переключает тумблер (TOGGLE): экран подтверждается строкой-переключателем. */
    private fun isToggleStep(step: SimpleSteps.Step): Boolean =
        SemanticCatalog.variantControl(step.id) == SemanticCatalog.ActionType.TOGGLE ||
            step.actionType == SimpleSteps.ActionType.TOGGLE

    /** Тумблер в строке найденной подписи (с геометрией СВОЕЙ строки). */
    private fun hasSwitchRow(root: AccessibilityNodeInfo, texts: List<String>): Boolean =
        SwitchFinder.findSwitch(root, texts) != null

    /**
     * Строка цели подтверждена переключателем: для TOGGLE-шага одного текста мало —
     * заголовок ленты с теми же словами объявлял шаг применимым, и тумблер искался на
     * чужом экране (music_sys, прогон 25.10).
     */
    private fun targetRowConfirmed(step: SimpleSteps.Step, texts: List<String>): Boolean {
        if (!isToggleStep(step)) return true
        val root = service.rootInActiveWindow ?: return false
        val found = SwitchFinder.findSwitch(root, texts) != null
        recycleNode(root)
        if (!found) {
            AppLog.i(TAG, "target text without switch — screen not confirmed (${step.id})")
        }
        return found
    }

    /**
     * Подтверждение с задержкой (msa): кнопка «Отозвать»/«ОК» становится активной
     * только после отсчёта MIUI (~10 c). Три фазы, и у каждой свой НАБЛЮДАЕМЫЙ сигнал:
     *
     * 1. ПОЯВЛЕНИЕ диалога — короткое окно [MSA_DIALOG_APPEAR_WAIT_MS]. Присутствие
     *    считается по КНОПКЕ диалога (кликабельной или отсчётной), а не по подстроке
     *    заголовка: «Отзыв разрешения» есть в confirmTexts как заголовок, и подстрочный
     *    признак делал диалог «вечным» — `dialogGone` не мог стать true (прогон rmvcp6zzq:
     *    `revoke NOT confirmed dialogGone=false` при уже уведённом экране);
     * 2. АКТИВАЦИЯ кнопки — окно берётся из отсчёта в подписи кнопки ([countdownSeconds]),
     *    фолбэк — полный [MSA_REVOKE_WAIT_MAX_MS]; сверху окно урезается остатком бюджета НАД
     *    резервом на тумблер и verify. В фазе отсчёта тумблер НЕ опрашивается (прежние ~40
     *    полных чтений дерева), сигнал прогресса — смена отсчётной подписи;
     * 3. SETTLE после тапа — не больше [MSA_REVOKE_SETTLE_MAX_MS] и не больше остатка над
     *    резервом. Повтор тапа — только если кнопка СНОВА кликабельна и прошло
     *    [MSA_SETTLE_RETRY_MIN_MS].
     *
     * Успех — только когда ушли И кнопка, И прогресс, И тумблер в целевом состоянии;
     * провал называет причину (`button=`/`progress=`/`switch=`) и снимает дамп ДО закрытия
     * остаточного диалога (уведённый экран ничего не объясняет).
     */
    internal suspend fun confirmDelayedRevoke(
        step: SimpleSteps.Step,
        confirmTexts: List<String>,
        switchTexts: List<String>,
        /** Диалог отзыва уже наблюдался окном эффекта (A2): фаза 1 не повторяется. */
        dialogObserved: Boolean = false
    ): Boolean {
        if (confirmTexts.isEmpty()) return false
        // Верхняя граница окон — остаток бюджета НАД резервом на тумблер и verify; сам
        // бюджет шага не меняется.
        val budgetAboveReserve = budgetAboveReserveMs()
        // Причина по умолчанию: обычный провал подтверждения. Ветки ниже её уточняют.
        lastRevokeReason = REASON_REVOKE_NOT_CONFIRMED
        // Пост-таповое состояние строки не наследуется: сбрасывается на входе в отзыв.
        revokeStateReadAfterTap = null

        // Фаза 1: появление диалога отзыва (короткое окно с ранним выходом). Если диалог уже
        // наблюдал гейт эффекта (A2), то же ожидание не повторяется.
        val dialogAppeared = if (dialogObserved) {
            true
        } else {
            waitFor(
                stepId = step.id,
                reason = WAIT_DIALOG_APPEAR,
                timeoutMs = MSA_DIALOG_APPEAR_WAIT_MS,
                pollMs = WAIT_POLL_MS
            ) { readRevokeDialog(confirmTexts).let { d -> d.present.also { d.recycle() } } }
        }
        if (!dialogAppeared) {
            // Признаков диалога нет: единственное честное доказательство — фактическое
            // состояние тумблера (отзыв мог примениться прямо по чекбоксу).
            if (msaSwitchInTargetState(step, switchTexts)) {
                AppLog.i(TAG, "msa: нет диалога подтверждения, тумблер в целевом состоянии")
                return true
            }
            // A3: снимок момента «диалога нет». Общий дамп провала снимается уже после закрытия
            // остатков и на вопрос «появлялся ли диалог» ответить не может (прогон rldmy9x8y:
            // дамп с failureReason=revoke_not_confirmed показал список без диалога).
            captureMissingDialogSnapshot(step, REASON_DIALOG_MISSING)
            AppLog.w(
                TAG,
                "msa: no revoke dialog within ${MSA_DIALOG_APPEAR_WAIT_MS}ms (step=${step.id})"
            )
        }

        // Отсчёт из подписи кнопки («Отозвать (9 с)» → 9): ждём ровно N, а не полный лимит;
        // не разобрали подпись — фолбэк на полный [MSA_REVOKE_WAIT_MAX_MS].
        val countdownNow = readRevokeDialog(confirmTexts).let { d ->
            val seconds = countdownSeconds(d.countdownLabel)
            d.recycle()
            seconds
        }

        // Фаза 2: ожидание активной кнопки (отсчёт MIUI). Общий лимит не увеличиваем:
        // из него вычитаем время, потраченное на появление диалога.
        val activationWindow = msaActivationWindowMs(countdownNow, budgetAboveReserve)
        var countdownLogged = false
        var progressSeen = false
        var lastTapAt = 0L
        var taps = 0
        val tapped = if (activationWindow <= 0L) {
            AppLog.w(
                TAG,
                "msa: activation window exhausted budget=${remainingBudgetMs()}ms step=${step.id}"
            )
            false
        } else {
            withTimeoutOrNull(activationWindow) {
                while (!cancelled) {
                    val dialog = readRevokeDialog(confirmTexts)
                    if (dialog.countdownLabel != null) {
                        // Отсчёт: MIUI держит «Отозвать (N с)» неактивной — тап в это время
                        // кнопку не нажимает (прогон rmua0pt7i). Тумблер здесь НЕ читаем.
                        progressSeen = true
                        if (!countdownLogged) {
                            AppLog.i(TAG, "msa: waiting for revoke countdown '${dialog.countdownLabel}'")
                            countdownLogged = true
                        }
                        dialog.recycle()
                        delay(MSA_CONFIRM_POLL_MS)
                        continue
                    }
                    val node = dialog.button
                    if (node == null) {
                        // Кнопки диалога нет: диалог либо ушёл (подтвердим состоянием
                        // тумблера после выхода), либо отсчёт ещё не отрисован.
                        dialog.recycle()
                        break
                    }
                    val now = System.currentTimeMillis()
                    if (taps < MSA_TAP_MAX && node.isClickable && now - lastTapAt >= MSA_TAP_RETRY_MIN_MS) {
                        taps++
                        lastTapAt = now
                        val ok = tapNode(node)
                        dialog.recycle()
                        if (ok) return@withTimeoutOrNull true
                    } else {
                        dialog.recycle()
                    }
                    delay(MSA_CONFIRM_POLL_MS)
                }
                false
            } ?: false
        }

        if (!tapped) {
            // Кнопка так и не была нажата: подтверждаем по фактическому состоянию
            // тумблера (MIUI 13 отзывает прямо по чекбоксу), иначе честный fail.
            if (msaSwitchInTargetState(step, switchTexts)) {
                AppLog.i(TAG, "msa: кнопка не активировалась, тумблер в целевом состоянии")
                return true
            }
            AppLog.w(
                TAG,
                "msa: revoke button not tapped progress=$progressSeen " +
                    "window=${activationWindow}ms taps=$taps step=${step.id}"
            )
            // Диалог мог остаться открытым — он уносит следующий шаг в чужой экран, поэтому
            // здесь тот же порядок, что и после settle: дамп ДО закрытия, затем закрытие.
            if (readRevokeDialog(confirmTexts).let { d -> d.present.also { d.recycle() } }) {
                captureRevokeDialogSnapshot(step)
            }
            closeLeftoverDialog(step)
            return false
        }
        val settleCap = MSA_PROGRESS_CLOSE_MAX_MS
        // Лог приёмки: виден и запрошенный потолок, и фактически данное окно — иначе «медленная
        // прошивка» и «недоделанный бюджет» на приёмке неразличимы.
        val settleWindow = msaSettleWindowMs(budgetAboveReserve)
        AppLog.i(
            TAG,
            "msa: revoke tapped, settle window=${settleWindow}ms cap=${settleCap}ms " +
                "budget=${remainingBudgetMs()}ms reserve=${REENTRY_RESERVE_MS}ms " +
                "truncated=${settleWindow < settleCap}"
        )
        if (settleWindow <= 0L) {
            AppLog.w(TAG, "msa: settle window is zero — budget exhausted step=${step.id}")
            StepDiagnostics.note(step.id, "DRILL", REASON_SETTLE_WINDOW_ZERO)
            lastRevokeReason = REASON_SETTLE_WINDOW_ZERO
            return false
        }

        // Фаза 3: settle через ЕДИНУЮ политику ожидания ([UiWait.untilStable]). Подтверждение —
        // ДВА одинаковых сигнала подряд: диалог подтверждённо ушёл ИЛИ строка читается в цели.
        // Мигнувшее чтение, смена сигнала и пустой корень серию сбрасывают.
        val phaseStart = System.currentTimeMillis()
        val deadline = phaseStart + settleWindow
        var retried = false
        var outcome = waitForStable(
            stepId = step.id,
            reason = WAIT_REVOKE_SETTLE,
            timeoutMs = settleWindow,
            pollMs = MSA_CONFIRM_POLL_MS,
            confirmations = 2
        ) { readRevokeObservation(confirmTexts, step, switchTexts).signal }

        // Отмена ≠ провал: финальное чтение и дамп при отмене не выполняются вовсе.
        if (cancelled) {
            lastRevokeReason = REASON_CANCELLED
            AppLog.i(TAG, "msa: settle cancelled step=${step.id}")
            return false
        }

        // Повтор тапа — ПОСЛЕ исхода ожидания: решение принимает чистая функция, повтор внутри
        // предиката запрещён (предикат обязан быть без побочных эффектов).
        if (!outcome.hit) {
            val observation = readRevokeObservation(confirmTexts, step, switchTexts)
            val now = System.currentTimeMillis()
            val retryAllowed = msaRetryDecision(
                alreadyRetried = retried,
                buttonPresent = observation.buttonPresent,
                progressPresent = observation.progressPresent,
                elapsedSinceTapMs = now - lastTapAt,
                elapsedSincePhaseStartMs = now - phaseStart,
                remainingPhaseMs = deadline - now
            )
            if (retryAllowed) {
                retried = true
                AppLog.i(TAG, "msa: диалог не закрылся — повторный тап подтверждения")
                val dialog = readRevokeDialog(confirmTexts)
                val node = dialog.button
                if (node != null) tapNode(node)
                dialog.recycle()
                val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(0L)
                outcome = waitForStable(
                    stepId = step.id,
                    reason = WAIT_REVOKE_SETTLE_RETRY,
                    timeoutMs = remaining,
                    pollMs = MSA_CONFIRM_POLL_MS,
                    confirmations = 2
                ) { readRevokeObservation(confirmTexts, step, switchTexts).signal }
                if (cancelled) {
                    lastRevokeReason = REASON_CANCELLED
                    AppLog.i(TAG, "msa: settle cancelled step=${step.id}")
                    return false
                }
            }
        }

        // Финальная классификация: ОДНО чтение вне предиката. Оно же — единственный источник
        // пост-тапового состояния строки: lastReadSwitchState доказательством пост-тапового
        // чтения не является (его пишет и дотаповый путь).
        val final = readRevokeObservation(confirmTexts, step, switchTexts)
        if (final.rowChecked != null) revokeStateReadAfterTap = final.rowChecked
        val settleElapsed = System.currentTimeMillis() - phaseStart
        val stopReason = when {
            final.dialogPresent -> REASON_PROGRESS_DIALOG_TIMEOUT
            final.unknown -> REASON_NO_ROOT_WINDOW
            else -> null
        }
        if (stopReason != null) {
            AppLog.w(
                TAG,
                "msa: settle finished without signal reason=$stopReason " +
                    "elapsed=${settleElapsed}ms window=${settleWindow}ms step=${step.id}"
            )
            StepDiagnostics.note(step.id, "DRILL", stopReason)
            lastRevokeReason = stopReason
            captureRevokeDialogSnapshot(step)
            closeLeftoverDialog(step)
            return false
        }

        val switchOk = verifySwitchState(step, switchTexts)
        // Успех — ТОЛЬКО полный факт: подтверждённый сигнал (диалог ушёл ИЛИ строка в цели) И
        // verify прочитал целевое состояние дважды подряд. Прежняя ветка `dialogGone &&
        // onTargetScreen` давала «успех» при живом чекбоксе (прогон rmuvlyyor).
        if (outcome.hit && switchOk) {
            AppLog.i(TAG, "msa: revoke confirmed step=${step.id}")
            return true
        }
        // Строка не в цели: состояние считается прочитанным только при ПОСТ-ТАПОВОМ чтении
        // ([revokeStateReadAfterTap]); lastReadSwitchState доказательством не является.
        if (revokeStateReadAfterTap == null) {
            readSwitchState(step)?.let { revokeStateReadAfterTap = it }
        }
        lastRevokeReason = if (revokeStateReadAfterTap == null) {
            REASON_STATE_UNREADABLE
        } else {
            REASON_REVOKE_NOT_CONFIRMED
        }
        AppLog.w(
            TAG,
            "msa: revoke NOT confirmed step=${step.id} reason=$lastRevokeReason " +
                "signal=${outcome.value} elapsed=${settleElapsed}ms " +
                "button=${if (final.buttonPresent) "есть" else "нет"} " +
                "progress=${if (final.progressPresent) "есть" else "нет"} " +
                "switch=${revokeStateReadAfterTap}"
        )
        // Дамп снимается ДО любого BACK: с уведённого экрана причина не читается, а закрытие
        // остаточного диалога меняет экран (условие приёмки круга 18.10).
        captureRevokeDialogSnapshot(step)
        // Незавершённое действие не должно утекать в следующий шаг: открытый диалог
        // отзыва перекрывал старт sys_recommendations (прогоны rmuslthv7, rmuvlyyor:
        // `skip foreign confirm dialog step=sys_recommendations owner=msa`).
        closeLeftoverDialog(step)
        return false
    }

    /**
     * Закрывает оставшийся диалог шага: негативная кнопка, иначе РОВНО ОДИН системный BACK.
     * Второй слепой BACK уводил шаг на чужой экран (прогон rmvcp6zzq: `BACK attempt=2` →
     * финал «Пароли и безопасность»), поэтому после закрытия шаг обязан вернуться на свой
     * экран — [returnToStepScreenAfterLeftover].
     */
    private suspend fun closeLeftoverDialog(step: SimpleSteps.Step) {
        if (!leftoverDialogVisible(step)) return
        val root = service.rootInActiveWindow
        val node = root?.let { findClickableByText(it, DIALOG_NEGATIVE_TEXTS) }
        if (root != null) recycleNode(root)
        if (node != null) {
            val label = buttonLabel(node)
            val tapped = tapNode(node)
            recycleNode(node)
            AppLog.i(TAG, "leftover dialog: tapped '$label' ok=$tapped step=${step.id}")
            if (tapped) {
                // Ждём ФАКТИЧЕСКОГО закрытия, а не фиксированную паузу.
                val closed = waitFor(
                    stepId = step.id,
                    reason = WAIT_DIALOG_APPEAR,
                    timeoutMs = CONFIRM_RETRY_MS,
                    pollMs = WAIT_POLL_FAST_MS
                ) { !leftoverDialogVisible(step) }
                if (closed) {
                    returnToStepScreenAfterLeftover(step)
                    return
                }
            }
        }
        AppLog.w(TAG, "leftover dialog: BACK attempt=1 step=${step.id}")
        pressBack()
        waitFor(
            stepId = step.id,
            reason = WAIT_DIALOG_APPEAR,
            timeoutMs = CONFIRM_RETRY_MS,
            pollMs = WAIT_POLL_FAST_MS
        ) { !leftoverDialogVisible(step) }
        if (leftoverDialogVisible(step)) {
            AppLog.w(TAG, "leftover dialog: still open after single BACK step=${step.id}")
        }
        returnToStepScreenAfterLeftover(step)
    }

    /**
     * Возврат на экран шага после закрытия остаточного диалога (образец [retryEnterStep]):
     * брошенный на «Пароли и безопасность» откат/следующий шаг терял свой экран.
     * Один проход и без петель — повтор входа уже ограничен своими гейтами.
     */
    private suspend fun returnToStepScreenAfterLeftover(step: SimpleSteps.Step) {
        if (onTargetScreen(step) || isForegroundStepPackage(step)) return
        val reEntered = retryEnterStep(step)
        AppLog.i(
            TAG,
            "leftover dialog: return to step screen ok=$reEntered " +
                "screen=${activePackage() ?: "-"} step=${step.id}"
        )
        StepDiagnostics.note(step.id, "MSA", "leftover_return ok=$reEntered")
    }

    /**
     * Диалог-остаток шага всё ещё на экране. Присутствие считается по КНОПКЕ диалога
     * (подтверждения в любом состоянии либо негативной), а не по подстроке confirm-текста:
     * заголовок «Отзыв разрешения» матчился всегда, и диалог выглядел вечным.
     */
    private fun leftoverDialogVisible(step: SimpleSteps.Step): Boolean {
        val root = service.rootInActiveWindow ?: return false
        val dialog = readRevokeDialog(confirmTextsFor(step), root)
        val negative = findClickableByText(root, DIALOG_NEGATIVE_TEXTS)
        val visible = dialog.present || negative != null
        recycleNode(negative)
        dialog.recycle()
        recycleNode(root)
        return visible
    }

    /**
     * Сигналы диалога отзыва с ОДНОГО чтения дерева: кликабельная кнопка подтверждения
     * (по ней тапаем), отсчётная подпись (сигнал ПРОГРЕССА отсчёта MIUI). Отсчётная кнопка
     * неактивна, поэтому [findDialogConfirmButton] её не отдаёт — ищем отдельно, но в любом
     * состоянии; заголовок/сообщение ([isDialogMarkerNode]) отсекаем, как и при отборе кнопки.
     */
    private inner class RevokeDialogSignals(
        val button: AccessibilityNodeInfo?,
        val countdownLabel: String?,
        /** Узел фазы отзыва: прогресс-бар или подпись «Отзыв разрешения…». */
        val progressNode: AccessibilityNodeInfo? = null
    ) {
        /** Диалог на экране: кнопка, отсчёт ИЛИ прогресс отзыва — в любом состоянии. */
        val present: Boolean get() = button != null || countdownLabel != null || progressNode != null

        fun recycle() {
            recycleNode(button)
            recycleNode(progressNode)
        }
    }

    private fun readRevokeDialog(confirmTexts: List<String>): RevokeDialogSignals {
        val root = service.rootInActiveWindow ?: return RevokeDialogSignals(null, null)
        return readRevokeDialog(confirmTexts, root).also { recycleNode(root) }
    }

    private fun readRevokeDialog(
        confirmTexts: List<String>,
        root: AccessibilityNodeInfo
    ): RevokeDialogSignals {
        // Отсчёт ищем ПЕРВЫМ: неактивную кнопку штатный отбор не отдаёт, а подменять её
        // кнопкой из роли нельзя — тап по отсчётной кнопке не нажимает ничего (rmua0pt7i).
        val countdownNode = NodeTree.findAllInTree(root, predicate = { n ->
            !isDialogMarkerNode(n, emptyList()) &&
                (n.isClickable || isDialogButtonNode(n)) &&
                isCountdownLabel(buttonLabel(n))
        }).firstOrNull()
        val label = countdownNode?.let { buttonLabel(it) }
        recycleNode(countdownNode)
        // Фаза отзыва: у диалога прогресса НЕТ ни кнопки, ни отсчёта — прежний признак его не
        // видел, settle выходил сразу и verify читал экран, перекрытый диалогом (прогон
        // rmvgvhbzu: `revoke_settle elapsed=355ms hit=true` → ложный `revoke_not_confirmed`).
        val progressNode = NodeTree.findAllInTree(root, predicate = { n ->
            val cls = n.className?.toString().orEmpty()
            val id = n.viewIdResourceName.orEmpty()
            cls.contains("ProgressBar") || id.endsWith(":id/progress") ||
                isRevokeProgressText(n.text?.toString(), confirmTexts)
        }).firstOrNull()
        return RevokeDialogSignals(findDialogConfirmButton(root, confirmTexts), label, progressNode)
    }

    /**
     * Подпись фазы отзыва: начинается с текста подтверждения и заканчивается многоточием
     * («Отзыв разрешения…»). Именно так MIUI подписывает ожидание; строка стоит в `confirmTexts`
     * как заголовок, поэтому сравниваем по началу, а не по равенству.
     */
    private fun isRevokeProgressText(text: String?, confirmTexts: List<String>): Boolean {
        val raw = text?.trim().orEmpty()
        if (raw.isEmpty()) return false
        if (!raw.endsWith("…") && !raw.endsWith("...")) return false
        val normalized = TextMatcher.normalize(raw)
        return confirmTexts.any { c ->
            val marker = TextMatcher.normalize(c)
            marker.isNotEmpty() && normalized.startsWith(marker)
        }
    }

    /** Секунды из отсчётной подписи кнопки («Отозвать (9 с)» → 9); null — не разобрали. */
    internal fun countdownSeconds(label: String?): Int? {
        if (label == null || !isCountdownLabel(label)) return null
        val digits = Regex("\\d+").find(TextMatcher.normalize(label))?.value ?: return null
        return digits.toIntOrNull()
    }

    /**
     * Дамп экрана с ещё живым диалогом отзыва: снимается ДО любого BACK, иначе причина
     * провала читается с уже уведённого экрана (условие приёмки круга 18.10). В прямом
     * прогоне профиль определён в [run]; при вызове вне шага (unit-тесты) дампа нет.
     */
    private suspend fun captureRevokeDialogSnapshot(step: SimpleSteps.Step) {
        if (!::romProfile.isInitialized) return
        DiagnosticSnapshotManager.captureAndSaveSnapshot(
            service,
            step.id,
            REASON_REVOKE_DIALOG_OPEN,
            service.rootInActiveWindow,
            romProfile,
            activePackage()
        )
    }

    /** Случаи, для которых дамп в ЭТОМ ПРОГОНЕ уже снят: один снимок на случай, не на шаг. */
    private val snapshotCasesClaimed = HashSet<String>()

    /** Id прогона, к которому относится содержимое [snapshotCasesClaimed]. */
    private var snapshotRunId: String? = null

    /**
     * Право на одноразовый снимок случая `<шаг>#<причина>`.
     *
     * Дедуп считается на ПРОГОН ([StepDiagnostics.currentRunId]), а не на исполнение шага:
     * прогон — это форвард и откат одной сессии (`beginRun()` вызывается один раз, на первом
     * шаге), поэтому один и тот же случай не плодит файл в каждой фазе.
     *
     * `currentRunId() == null` — прогон ещё не начинался (откат после перезапуска процесса,
     * unit-тесты): снимок пишется БЕЗ дедупа. Терять дамп раннего провала нельзя, а число
     * вызовов уже ограничено — причины срабатывают одноразово на исполнение шага.
     */
    internal fun claimSnapshotCase(stepId: String, reason: String): Boolean =
        claimSnapshotCaseForRun(StepDiagnostics.currentRunId(), stepId, reason)

    /** Дедуп снимков по явному id прогона (null — дедупа нет). internal — для тестов. */
    internal fun claimSnapshotCaseForRun(runId: String?, stepId: String, reason: String): Boolean {
        if (runId == null) return true
        if (snapshotRunId != runId) {
            snapshotRunId = runId
            snapshotCasesClaimed.clear()
        }
        return snapshotCasesClaimed.add("$stepId#$reason")
    }

    /**
     * A3/A.2: одноразовый дамп дерева в момент, когда ожидаемый диалог так и не появился
     * (`dialog_missing` — истекло окно ожидания; `tap_no_effect` — тап не дал эффекта даже
     * после координатного повтора; `wall_skipped_with_markers` — опросы стен исчерпаны, а
     * маркеры стены на экране). Снимается ДО любого закрытия диалога и BACK: уведённый
     * экран ничего не объясняет. Повтор того же случая в прогоне файл не дублирует — пишется
     * нота `snapshot already taken`. Файловый ввод-вывод идёт на IO: шаг не задерживается.
     */
    private suspend fun captureMissingDialogSnapshot(step: SimpleSteps.Step, reason: String) {
        if (!::romProfile.isInitialized) return
        if (!claimSnapshotCase(step.id, reason)) {
            AppLog.i(TAG, "diag: snapshot already taken for ${step.id}#$reason")
            return
        }
        withContext(Dispatchers.IO) {
            DiagnosticSnapshotManager.captureAndSaveSnapshot(
                service,
                step.id,
                reason,
                service.rootInActiveWindow,
                romProfile,
                activePackage()
            )
        }
    }

    /**
     * Фактическое состояние тумблера msa в целевом (по умолчанию — 2 чтения ПОДРЯД):
     * без диалога отзыва это единственное честное доказательство, что доступ отозван.
     */
    private suspend fun msaSwitchInTargetState(
        step: SimpleSteps.Step,
        switchTexts: List<String>,
        timeoutMs: Long = 600L
    ): Boolean = UiWait.until(
        timeoutMs = timeoutMs,
        pollMs = WAIT_POLL_FAST_MS,
        confirmations = WAIT_CONFIRM_READS,
        isCancelled = { cancelled }
    ) {
        val root = service.rootInActiveWindow
        val node = root?.let { findSwitchByText(it, switchTexts) }
        val ok = node != null && SwitchFinder.isChecked(node) == step.targetChecked
        recycleNode(node)
        recycleNode(root)
        ok
    }.hit

    /**
     * Дополнительная цель варианта (второй экран/второй тумблер): «Назад» (back раз),
     * drillPath, затем тумблер или кнопка-действие.
     */
    private suspend fun executeExtraTarget(
        step: SimpleSteps.Step,
        target: SemanticCatalog.ExtraTarget
    ): Boolean {
        repeat(target.back) {
            if (cancelled) return false
            if (!awaitOverlayReadyOrPause()) return false
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            delay(UI_SETTLE_DELAY_MS)
        }
        for ((levelIndex, levelTexts) in target.drillPath.withIndex()) {
            if (cancelled) return false
            if (!awaitOverlayReadyOrPause()) return false
            if (!drillIntoLevel(step, levelIndex, levelTexts, target.drillPath)) {
                // Необязательная цель (подменю есть не на всех сборках): её
                // непроходимый уровень не валит шаг.
                if (target.optional) {
                    AppLog.i(
                        TAG,
                        "optional target drill skipped step=${step.id} level=${levelIndex + 1}"
                    )
                    StepDiagnostics.note(
                        step.id, "EXTRA", "optional_drill_skipped level=${levelIndex + 1}"
                    )
                    return true
                }
                return false
            }
            delay(UI_SETTLE_DELAY_MS)
            handleConsentWalls(step)
        }
        if (target.itemTexts.isEmpty()) return target.optional
        // Строк-целей в одной цели может быть несколько (Карусель: «Реклама на Экране
        // блокировки» + «Включить персонализированные услуги» в том же подменю) —
        // каждая проверяется и гасится отдельно, со своим логом результата.
        var allRowsOk = true
        for (text in target.itemTexts) {
            if (cancelled) return false
            if (!toggleExtraRow(step, target, text)) allRowsOk = false
        }
        if (!allRowsOk && target.control == SemanticCatalog.ActionType.TAP_CONFIRM) {
            // Экран без тумблера: кнопка-действие (Google «Реклама»).
            return tapActionButton(step, target.itemTexts).success
        }
        return allRowsOk
    }

    /**
     * Одна строка-цель: состояние читается до тапа, тапаем только при несовпадении,
     * результат пишется в лог (`extra target toggled|already_off|absent step=… text='…'`).
     * Исчезнувшая строка не считается сбоем: на повторном прогоне зависимая строка
     * пропадает вместе с главным тумблером.
     *
     * В ОТКАТЕ правило другое, и оно ОДНО на всю ветку: [ReverseExtras.decide] решает по
     * снимку `checked_before` (тумбили ли мы строку, видна ли она сейчас, совпало ли
     * состояние), а токены лога — `already_original|unreadable|applied|failed … reason=…`.
     * Копий этих условий в раннере нет: иначе тест гонял бы правила, а не рабочий код.
     */
    private suspend fun toggleExtraRow(
        step: SimpleSteps.Step,
        target: SemanticCatalog.ExtraTarget,
        text: String
    ): Boolean {
        handleConsentWalls(step)
        val root = service.rootInActiveWindow ?: return false
        recycleNode(root)
        // Откат: целевое состояние берём из снапшота (`<stepId>#extra:<подпись>`), а не из
        // каталога, иначе «возврат» повторял бы включение оптимизации.
        val rev = reverseCtx
        val key = extraToggleKey(step.id, text)
        val snapshotValue = rev?.snapshot?.get(key)
        // Строку ищем прокруткой: она может стоять на кромке экрана (см. KDoc
        // [findSwitchByTextWithScroll]).
        val switch = findSwitchByTextWithScroll(listOf(text), logLabel = "${step.id}:$text")
        val checkedNow = switch?.let { SwitchFinder.isChecked(it) }
        // В откате решение принимает [ReverseExtras.decide]; ветки ниже только маппят
        // исход на действие. `mainSwitchIsOff` здесь читается исключительно ради поля
        // main_off= в логе — в решающей позиции ветки отката его нет.
        val effectiveTarget: SemanticCatalog.ExtraTarget
        if (rev != null) {
            when (val decision = ReverseExtras.decide(switch != null, checkedNow, snapshotValue)) {
                is ExtraRestoreDecision.AlreadyOriginal -> {
                    AppLog.i(
                        TAG,
                        "extra target already_original step=${step.id} text='$text' " +
                            "reason=${decision.reason}"
                    )
                    StepDiagnostics.note(
                        step.id, "EXTRA", "already_original text=$text reason=${decision.reason}"
                    )
                    rev.extras += ReverseExtraResult(
                        text, ReverseOutcome.ALREADY_ORIGINAL, decision.reason
                    )
                    recycleNode(switch); recycleNode(root)
                    return true
                }

                is ExtraRestoreDecision.Unreadable -> {
                    val mainOff = mainSwitchIsOff(step)
                    AppLog.w(
                        TAG,
                        "extra target unreadable step=${step.id} text='$text' " +
                            "reason=${decision.reason} main_off=$mainOff"
                    )
                    StepDiagnostics.note(
                        step.id, "EXTRA",
                        "unreadable text=$text reason=${decision.reason} main_off=$mainOff"
                    )
                    rev.extras += ReverseExtraResult(
                        text, ReverseOutcome.UNREADABLE, decision.reason
                    )
                    recycleNode(root)
                    return false
                }

                is ExtraRestoreDecision.Toggle ->
                    effectiveTarget = target.copy(targetChecked = decision.target)
            }
        } else {
            effectiveTarget = target
            if (switch == null) {
                // «Строки нет» ≠ «цель выполнена»: браузерный шаг отчитывался `toggled`,
                // когда прокрутка не нашла тумблер, а он остался включённым (прогон
                // rmuod5cmm). Законное исчезновение — только при уже выключенном главном
                // тумблере: тогда зависимая строка пропадает вместе с функцией.
                if (mainSwitchIsOff(step)) {
                    AppLog.i(TAG, "extra target absent_main_off step=${step.id} text='$text'")
                    StepDiagnostics.note(step.id, "EXTRA", "absent text=$text main_off=true")
                    return true
                }
                if (target.optional) {
                    AppLog.i(TAG, "extra target optional_absent step=${step.id} text='$text'")
                    StepDiagnostics.note(step.id, "EXTRA", "absent_optional text=$text")
                    return true
                }
                AppLog.w(TAG, "extra target absent step=${step.id} text='$text' main_off=false")
                StepDiagnostics.note(step.id, "EXTRA", "absent text=$text main_off=false")
                return false
            }
        }
        val node = switch ?: return false
        val checked = checkedNow ?: return false
        // Цель может требовать включения, поэтому целевое состояние берём у цели,
        // а не у шага (в откате цель подменена значением снапшота).
        val needed = checked != effectiveTarget.targetChecked
        // R1: снапшот фактического состояния КАЖДОЙ тумбленной строки-цели. Без него
        // откат не знает, возвращать ли зависимую строку (карусель гасит четыре
        // подстроки, а снимок хранил только главный тумблер). Строка, уже стоящая в
        // целевом состоянии, не пишется: откат её и не трогает. В САМОМ откате снапшот
        // не пишется вовсе: иначе возврат перезаписывает значение, по которому возвращает.
        if (needed && rev == null) recordCheckedBefore(key, checked, markToggled = false)
        if (!needed) {
            // В откате недостижимо: [ReverseExtras.decide] уже вернул AlreadyOriginal.
            recycleNode(node); recycleNode(root)
            AppLog.i(TAG, "extra target already_off step=${step.id} text='$text'")
            return true
        }
        val tapped = tapNode(node)
        recycleNode(node); recycleNode(root)
        if (!tapped) {
            if (rev != null) {
                AppLog.w(
                    TAG,
                    "extra target failed step=${step.id} text='$text' " +
                        "reason=${ReverseExtras.REASON_TAP_FAILED}"
                )
                rev.extras += ReverseExtraResult(
                    text, ReverseOutcome.FAILED, ReverseExtras.REASON_TAP_FAILED
                )
            } else {
                AppLog.w(TAG, "extra target tap failed step=${step.id} text='$text'")
            }
            return false
        }
        // Ранний выход: диалог цели появился ЛИБО состояние уже достигнуто —
        // фиксированные 600 мс тратились и там, где цель применяется мгновенно.
        waitFor(
            stepId = step.id,
            reason = WAIT_DIALOG_APPEAR,
            timeoutMs = CONFIRM_RETRY_MS,
            pollMs = WAIT_POLL_FAST_MS
        ) { extraTargetDialogOrState(effectiveTarget, listOf(text)) }
        // У цели бывает свой диалог: отказ («Отмена» на «Добавить в выбранные фото?»)
        // ИЛИ подтверждение («Выключить карусель экрана блокировки?» → «Подтвердить»,
        // дамп car_dlg2.xml). Взаимоисключающе: на диалоге подтверждения «Отмена»
        // отменила бы саму цель, поэтому confirmTexts цели отключает decline-путь.
        if (target.confirmTexts.isNotEmpty()) {
            if (tapConfirmIfNeeded(step, target.confirmTexts) == ConfirmOutcome.FAILED) {
                if (rev != null) {
                    AppLog.w(
                        TAG,
                        "extra target failed step=${step.id} text='$text' " +
                            "reason=${ReverseExtras.REASON_CONFIRM_FAILED}"
                    )
                    rev.extras += ReverseExtraResult(
                        text, ReverseOutcome.FAILED, ReverseExtras.REASON_CONFIRM_FAILED
                    )
                } else {
                    AppLog.w(TAG, "extra target confirm failed step=${step.id} text='$text'")
                }
                return false
            }
        } else if (target.drillPath.isNotEmpty()) {
            // Вложенный экран (подменю «Политика конфиденциальности»): диалог-заглушка
            // («Добавить в выбранные фото?») принадлежит строкам КОРНЕВОГО экрана, а
            // ожидание по 2.5 с на строку съедало бюджет шага карусели с пятью
            // тумблерами (прогон rmuoh815k: 20 с не хватало).
            AppLog.i(TAG, "extra target nested: decline wait skipped step=${step.id} text='$text'")
        } else {
            // Диалог-заглушка после тапа цели (Карусель обоев: «Отмена»).
            tapToggleDeclineIfNeeded(step)
        }
        // Без подтверждения фактического состояния цель «выполнено» не объявляет.
        // В откате состояние проверяется против значения снапшота (effectiveTarget).
        if (!verifyExtraTargetState(effectiveTarget, listOf(text))) {
            if (rev != null) {
                AppLog.w(
                    TAG,
                    "extra target failed step=${step.id} text='$text' " +
                        "reason=${ReverseExtras.REASON_NOT_VERIFIED}"
                )
                rev.extras += ReverseExtraResult(
                    text, ReverseOutcome.FAILED, ReverseExtras.REASON_NOT_VERIFIED
                )
            } else {
                AppLog.w(TAG, "extra target not verified step=${step.id} text='$text'")
            }
            return false
        }
        if (rev != null) {
            AppLog.i(
                TAG,
                "extra target applied step=${step.id} text='$text' " +
                    "reason=${ReverseExtras.REASON_TOGGLED}"
            )
            rev.extras += ReverseExtraResult(
                text, ReverseOutcome.APPLIED, ReverseExtras.REASON_TOGGLED
            )
        } else {
            AppLog.i(TAG, "extra target toggled step=${step.id} text='$text'")
        }
        return true
    }

    /**
     * Фолбэк варианта при неудаче drill/switch/verify (например Проводник:
     * основной путь через меню не найден → CLEAR_DATA_DECLINE).
     */
    private suspend fun fallbackAfterFailure(step: SimpleSteps.Step): Result? {
        val action = SemanticCatalog.fallbackAction(step.id) ?: return null
        if (action != FALLBACK_ACTION_CLEAR_DATA) return null
        AppLog.i(TAG, "variant fallback action=$action step=${step.id}")
        return executeClearDataDecline(step)
    }

    /** Целевой экран в foreground: приложение шага или Настройки для системных шагов. */
    private fun isForegroundTarget(step: SimpleSteps.Step, resolvedPkg: String?): Boolean {
        val root = service.rootInActiveWindow ?: return false
        val fg = root.packageName?.toString()
        recycleNode(root)
        val expected = resolvedPkg ?: step.launchPackage
        return if (expected != null) fg == expected else fg == SETTINGS_PACKAGE
    }

    /** Один relaunch интентов, если согласие увело с целевого экрана. */
    private suspend fun relaunchOnce(intents: List<Intent>): Boolean {
        for (intent in intents) {
            if (cancelled) return false
            try {
                val before = currentScreenText()
                service.startActivity(intent)
                reverseCtx?.relaunchUsed = true
                // Опрос вместо фиксированных 1600 мс: возврат на целевой экран виден сразу.
                waitFor(
                    stepId = currentStepId ?: "relaunch",
                    reason = WAIT_APP_ENTRY,
                    timeoutMs = CONTENT_WAIT_MS,
                    pollMs = WAIT_POLL_FAST_MS
                ) { currentScreenText() != before }
                return true
            } catch (e: Exception) {
                AppLog.w(TAG, "relaunch after consent failed: ${e.message}")
            }
        }
        return false
    }

    // ── Применимость шага: вход notif_* и чужой экран ────────────────────

    /**
     * Пакет-цель notif_*-шага: подпись приложения на экране уведомлений — признак
     * того, что открыт именно целевой экран, а не похожий чужой.
     */
    internal fun resolveNotifTarget(step: SimpleSteps.Step): String? {
        val candidates =
            (listOfNotNull(SemanticCatalog.launchPackage(step.id)) + candidatePackages(step))
                .distinct()
        return candidates.firstOrNull { isInstalled(it) } ?: candidates.firstOrNull()
    }

    /**
     * Вход notif_*-шага подтверждён: открыт экран уведомлений целевого приложения.
     * Если нет — повторяем собственный интент шага (EXTRA_APP_PACKAGE = цель): это
     * тот же интент, что MIUI открывает по «Уведомления» в сведениях о приложении.
     */
    private suspend fun verifyNotifEntry(
        step: SimpleSteps.Step,
        notifTarget: String?,
        keywords: List<String>
    ): Boolean {
        if (isAppNotificationScreen(notifTarget, keywords)) return true
        AppLog.w(TAG, "notif entry: экран '${step.id}' не подтверждён — повтор интента")
        StepDiagnostics.note(step.id, "NOTIF", "entry_retry pkg=${notifTarget ?: "-"}")
        if (!retryNotifIntent(step, notifTarget)) {
            StepDiagnostics.note(
                step.id, "NOTIF", "entry_intent_unavailable pkg=${notifTarget ?: "-"}"
            )
            return false
        }
        val ok = awaitEntryScreen(step, notifTarget, keywords, CONTENT_WAIT_MS)
        if (!ok) {
            StepDiagnostics.note(
                step.id, "NOTIF", "entry_not_verified pkg=${notifTarget ?: "-"}"
            )
        }
        return ok
    }

    /** Интент шага для конкретного пакета (EXTRA_APP_PACKAGE) — повтор входа notif_*. */
    private fun retryNotifIntent(step: SimpleSteps.Step, notifTarget: String?): Boolean {
        notifTarget ?: return false
        val intent = step.intents.firstOrNull {
            it.getStringExtra(Settings.EXTRA_APP_PACKAGE) == notifTarget
        } ?: return false
        return runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            service.startActivity(intent)
            true
        }.onFailure { AppLog.w(TAG, "notif entry retry failed: ${it.message}") }
            .getOrDefault(false)
    }

    /**
     * Экран уведомлений приложения: есть маркеры шага И подпись целевого приложения.
     * Вторая проверка обязательна — на «Заблокированном экране» MIUI ключевые слова
     * шага тоже встречаются («Показывать уведомления полностью»), а подписи
     * приложения там нет (прогон rmu8qhjhi: notif_appvault, notif_getapps).
     */
    internal fun isAppNotificationScreen(pkg: String?, keywords: List<String>): Boolean {
        if (keywords.isEmpty()) return false
        val root = service.rootInActiveWindow ?: return false
        val screenText = collectAllText(root)
        recycleNode(root)
        if (keywords.none { TextMatcher.normalizedContains(screenText, it) }) return false
        val label = appLabel(pkg)
        return label.isBlank() || TextMatcher.normalizedContains(screenText, label)
    }

    /** Подпись приложения (кэш в пределах прогона): «Темы», «GetApps», «Лента виджетов». */
    private fun appLabel(pkg: String?): String {
        pkg ?: return ""
        appLabelCache[pkg]?.let { return it }
        val label = runCatching {
            val pm = service.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrNull().orEmpty()
        appLabelCache[pkg] = label
        return label
    }

    /**
     * Проверка входного экрана: для notif_* — экран уведомлений приложения, для
     * остальных — любой из маркеров. Неподтверждённый вход дальше не разбирается.
     */
    /**
     * Пакет, который обязан выйти на передний план, прежде чем ТЕКСТ экрана подтвердит
     * интент. Остаток предыдущего шага остаётся в дереве доступности, и его маркеры
     * ложно подтверждали вход (прогон rmuybnsfu: carousel «подтвердился» по слову
     * «Включить» с экрана google_diagnostics и ушёл бурить чужой экран).
     * Интент целится в пакет, который УЖЕ на переднем плане (подэкраны Настроек) или не
     * имеет явной компоненты — гейта нет, подтверждение остаётся текстовым.
     */
    // internal — для тестируемости (SimpleRunnerRouteTest).
    internal fun entryGatePackage(intent: Intent): String? {
        // Неявный интент с пакетом (deep-link `fashiongallery://home` + setPackage) тоже
        // задаёт владельца экрана: без фолбэка подтверждение оставалось бы текстовым,
        // и маркеры чужого окна «подтверждали» вход (прогон rmuybnsfu, carousel).
        val pkg = intent.component?.packageName ?: intent.`package` ?: return null
        return if (activePackage().equals(pkg, ignoreCase = true)) null else pkg
    }

    // internal — для тестируемости (SimpleRunnerRouteTest).
    internal suspend fun awaitEntryScreen(
        step: SimpleSteps.Step,
        notifTarget: String?,
        markers: List<String>,
        timeoutMs: Long,
        requiredForeground: String? = null
    ): Boolean {
        val start = System.currentTimeMillis()
        while (true) {
            if (cancelled) return false
            // Пока на переднем плане ЧУЖОЙ пакет (остаток предыдущего шага), текст
            // экрана вход не подтверждает: ждём фактическую смену окна.
            val foregroundOk = requiredForeground == null ||
                activePackage().equals(requiredForeground, ignoreCase = true)
            if (foregroundOk) {
                if (step.id.startsWith(NOTIF_PREFIX)) {
                    if (isAppNotificationScreen(notifTarget, markers)) return true
                } else if (screenHasAny(markers)) {
                    return true
                }
            }
            if (System.currentTimeMillis() - start >= timeoutMs) return false
            delay(ENTRY_POLL_MS)
        }
    }

    /**
     * Шаг с маршрутом через Настройки оказался в чужом приложении (лаунчер вместо
     * Настроек) и целевых строк там нет: экрана шага на этом устройстве не существует.
     * Возвращаем `not_applicable` (skip), а не FAIL — отчёт не должен врать
     * (home_suggestions/appvault_* на POCO Launcher, прогон rmu8qhjhi).
     */
    /**
     * Активное окно — транзиентное (тост/мини-попап): его площадь на порядок меньше самого
     * крупного окна. Решения по маркерам/применимости на таком окне недостоверны.
     * Окна из [android.accessibilityservice.AccessibilityService.getWindows] НЕ рециклим:
     * они принадлежат сервису, а чтение ограничено bounds.
     */
    internal fun isTinyActiveWindow(): Boolean {
        val active = service.rootInActiveWindow ?: return false
        val activeRect = Rect().also { active.getBoundsInScreen(it) }
        recycleNode(active)
        val activeArea = activeRect.width().toLong() * activeRect.height()
        if (activeArea <= 0L) return false
        val windows = runCatching { service.windows }.getOrNull() ?: return false
        var maxArea = 0L
        for (window in windows) {
            val root = window.root ?: continue
            val r = Rect().also { root.getBoundsInScreen(it) }
            val area = r.width().toLong() * r.height()
            if (area > maxArea) maxArea = area
        }
        return maxArea > 0L && activeArea * 4L < maxArea
    }

    /**
     * Пакет шага на переднем плане И поверх нет модального окна: активный корень принадлежит
     * пакетам шага ([stepPackagesFor]: launchPackage + requiredPackages), это не alert-диалог
     * (`ConsentWallHandler.isAlertDialog`) и не крошечное модальное окно ([isTinyActiveWindow]).
     *
     * [isForeignWindowFor] для этой проверки не годится: он объявляет своими Настройки, лаунчеры
     * MIUI и системные поверхности, поэтому диалог над плеером прошёл бы как «не чужой».
     * Смысловой аналог — [ExtraReanchorAction.REANCHOR] («приложение в фокусе, экран не
     * подтверждён»). Только откат: зовётся ленивым предикатом решения входа.
     */
    private fun isStepPackageCleanlyInFocus(step: SimpleSteps.Step): Boolean {
        val root = service.rootInActiveWindow ?: return false
        val pkg = root.packageName?.toString()
        val alert = ConsentWallHandler.isAlertDialog(root)
        recycleNode(root)
        if (alert || pkg == null) return false
        if (!stepPackagesFor(step).any { it.equals(pkg, ignoreCase = true) }) return false
        return !isTinyActiveWindow()
    }

    /**
     * Окно drilling принадлежит ЧУЖОМУ приложению: шаг не тапает и не скроллит его
     * (прогон rmuyfjtvk: промо-ссылка свежей Mi Music открыла Google Play, и дрил продолжал
     * тапать и скроллить магазин). Свои окна — пакеты-цели шага ([stepPackagesFor]:
     * launchPackage плюс requiredPackages), resolvedPkg, пакеты route-подсказки, пакет
     * подтверждённого входа ([entryPackages]), плюс Настройки, лаунчеры MIUI, системные
     * поверхности и собственное окно. Пакет не прочитался — окно чужим не считается: иначе
     * шаг падал бы на мигающем дереве.
     */
    // internal — для тестируемости (SimpleRunnerRouteTest).
    internal fun isForeignWindowFor(step: SimpleSteps.Step): Boolean {
        val fg = activePackage() ?: return false
        if (entryPackages.any { it.equals(fg, ignoreCase = true) }) return false
        step.launchPackage?.let { if (it.equals(fg, ignoreCase = true)) return false }
        if (SETTINGS_PACKAGE.equals(fg, ignoreCase = true)) return false
        if (LAUNCHER_PACKAGES.any { it.equals(fg, ignoreCase = true) }) return false
        if (SYSTEM_SURFACE_PACKAGES.any { it.equals(fg, ignoreCase = true) }) return false
        val own = runCatching { service.packageName }.getOrNull()
        if (own != null && own.equals(fg, ignoreCase = true)) return false
        return true
    }

    /**
     * Семя набора «своих» окон шага: пакеты-цели ([stepPackagesFor]). Раньше семенем был один
     * launchPackage, и у шага с requiredPackages без launchPackage (carousel) набор оставался
     * пустым: `isForegroundStepPackage` (читает [stepPackagesFor]) считал окно своим, а
     * [isForeignWindowFor] — чужим, поэтому drill рубился на первом же уровне (прогон
     * rmvb6atul). Набор пакетов от этого не расширяется за пределы пакетов-целей шага.
     */
    // internal — для тестируемости (SimpleRunnerRouteTest).
    internal fun seedEntryPackages(step: SimpleSteps.Step) {
        entryPackages.clear()
        entryPackages.addAll(stepPackagesFor(step))
    }

    /**
     * Подтверждение экрана для доп. целей: пакет окна обязан быть «своим». Пустой набор и
     * непрочитанный пакет проверку не выполняют (прежнее поведение). Настройки «своими» не
     * становятся: расширенное семя не имеет права вернуть ложное подтверждение экрана
     * (прогон rmv6x9ts1, carousel: `markers_ok=true` на странице «Блокировка экрана»).
     */
    // internal — для тестируемости (SimpleRunnerRouteTest).
    internal fun extraTargetsPackageOk(livePackage: String?): Boolean =
        entryPackages.isEmpty() || livePackage == null ||
            entryPackages.any { it.equals(livePackage, ignoreCase = true) }

    /**
     * Один возврат в приложение шага после ухода в чужое окно (P4). Без CLEAR_TASK:
     * состояние приложения между шагами не теряем, задача просто выводится вперёд.
     */
    private suspend fun relaunchAppEntry(step: SimpleSteps.Step): Boolean {
        val pkg = step.launchPackage ?: return false
        val launch = runCatching { service.packageManager.getLaunchIntentForPackage(pkg) }
            .getOrNull() ?: return false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val started = runCatching { service.startActivity(launch) }.isSuccess
        if (!started) return false
        return awaitForegroundApp(step.id, pkg, APP_SCREEN_WAIT_MS)
    }

    internal fun isForeignScreenForSettingsStep(
        step: SimpleSteps.Step,
        resolvedPkg: String?
    ): Boolean {
        if (resolvedPkg != null || step.launchPackage != null) return false
        val fg = activePackage() ?: return false
        if (fg == SETTINGS_PACKAGE) return false
        val targets = searchTextsFor(step) + SemanticCatalog.itemTexts(step.id)
        return targets.isNotEmpty() && !screenHasAny(targets)
    }

    /**
     * Ведро причины пропуска: от него зависит текст отчёта. Смешивать «настройки нет
     * на устройстве», «её нет в лаунчере» и «робот не нашёл» нельзя — отчёт врал бы.
     */
    enum class SkipKind { NOT_ON_DEVICE, LAUNCHER_ABSENT, UNRESOLVED }

    /** Шаг настраивает лаунчер: его строки живут в настройках рабочего стола. */
    private fun isLauncherSettingsStep(step: SimpleSteps.Step): Boolean =
        step.id == "home_suggestions"

    // ─── Switch finding and toggling ──────────────────────────────────────
    // internal — для тестируемости (SimpleRunnerDialogActionTest).
    internal suspend fun findAndToggleSwitch(step: SimpleSteps.Step): Result {
        val mergedSearchTexts = searchTextsFor(step)
        if (mergedSearchTexts.isEmpty()) return Result(false, "no_switch")

        if (!awaitScreen(mergedSearchTexts)) {
            // Экран шага не открылся: если маркеров целевого экрана тоже нет, это не провал
            // автоматизации, а отсутствие настройки на прошивке (ux_program: пункта
            // «Программа улучшения качества» нет вовсе — прогон rmubgvwm5, отчёт врал FAIL).
            // Целевые строки могли оказаться ниже сгиба (Mi Music: тумблеры рекламы живут
            // в разделе «Дополнительные настройки» экрана «Расширенные настройки» — прогон
            // rmueebsvu, шаг зря объявлялся not_applicable), поэтому сначала прокручиваем.
            val markers = SemanticCatalog.screenMarkers(step.id)
            var recovered = scrollUntilScreenHasAny(mergedSearchTexts + markers)
            // Мы можем оказаться ВНЕ целевого приложения: relaunch после стены не поднял
            // активность (security_sys, прогон rmuwvcqiw: шаг остался в корне Настроек и
            // честно, но зря объявил настройку отсутствующей). Один повторный вход с
            // ожиданием целевого окна — прежде, чем объявлять настройку отсутствующей.
            // Один подъём входа на шаг: если чужое окно уже потребовало возврата — не дублируем.
            if (!recovered && !isForegroundStepPackage(step) &&
                foreignRelaunchStepId != step.id && retryEnterStep(step)
            ) {
                recovered = awaitScreen(mergedSearchTexts) ||
                    scrollUntilScreenHasAny(mergedSearchTexts + markers)
                // Критерий «экран найден» обязан совпадать с гейтом уверенности по маркерам:
                // иначе шаг заявлял «нашёл» там, где гейт потом давал markers_mismatch
                // (прогон rmvimewq4, security_sys: 26 с на чужом экране).
                recovered = recovered && (markers.isEmpty() || screenHasAny(markers))
                if (recovered) {
                    AppLog.i(TAG, "step ${step.id}: target screen found after re-entry")
                    StepDiagnostics.note(step.id, "APPLICABILITY", "recovered_after_reentry")
                }
            }
            if (!recovered) {
                if (markers.isEmpty() || screenHasAny(markers)) {
                    return Result(false, "switch_not_found")
                }
                AppLog.w(TAG, "step ${step.id}: экран шага не открылся, маркеров нет — шаг неприменим")
                StepDiagnostics.note(step.id, "APPLICABILITY", "screen_markers_absent")
                // Настройки лаунчера подаём отдельной причиной: отчёт скажет «настройки нет
                // в лаунчере», а не «нет на устройстве» и не «робот не нашёл».
                val absentReason =
                    if (isLauncherSettingsStep(step)) LAUNCHER_ABSENT else NOT_APPLICABLE
                return Result(false, absentReason)
            }
        }

        var currentRoot: AccessibilityNodeInfo? =
            service.rootInActiveWindow ?: return Result(false, "no_root_window")
        var switchNode: AccessibilityNodeInfo? = findSwitchByText(currentRoot, mergedSearchTexts)

        // Fallback: строка-цель может жить ниже сгиба даже когда экран шага открыт
        // (Cleaner: «Получать рекомендации» у нижней кромки; App Vault: за списком
        // карточек). Крутим до появления строки, но каждую прокрутку проверяем на
        // фактический сдвиг экрана: без сдвига список закончился или жест не дошёл —
        // тогда честный `switch_not_found` вместо сжигания бюджета шага.
        // Root не ресайклим, если нашли ноду (иначе IllegalStateException у switchNode).
        if (switchNode == null && mergedSearchTexts.isNotEmpty()) {
            recycleNode(currentRoot)
            currentRoot = null
            var stalled = 0
            for (attempt in 0 until ROW_SCROLL_ATTEMPTS) {
                if (cancelled) return Result(false, REASON_CANCELLED)
                AppLog.i(
                    TAG,
                    "switch: scroll attempt ${attempt + 1}/$ROW_SCROLL_ATTEMPTS " +
                        "for '${mergedSearchTexts.firstOrNull()}'"
                )
                val changed = scrollDownVerified()
                val root = service.rootInActiveWindow ?: return Result(false, "no_root_window")
                switchNode = findSwitchByText(root, mergedSearchTexts)
                if (switchNode != null) {
                    currentRoot = root
                    break
                }
                recycleNode(root)
                stalled = if (changed) 0 else stalled + 1
                if (stalled >= ROW_SCROLL_STALL_LIMIT) {
                    AppLog.w(
                        TAG,
                        "switch: scroll stalled after ${attempt + 1} attempt(s) " +
                            "for '${mergedSearchTexts.firstOrNull()}'"
                    )
                    StepDiagnostics.note(
                        step.id,
                        "SCROLL",
                        "stalled attempts=${attempt + 1} text=" + mergedSearchTexts.firstOrNull()
                    )
                    break
                }
            }
        }

        // Свой диалог подтверждения ВМЕСТО тумблера — действие шага (appvault_about:
        // строка «О ленте виджетов» открывает «Отключить службы?» → «Отключить»;
        // приёмочный прогон rmuojptft). Проверяем ДО гейта: тумблера на экране нет
        // вовсе, и гейт без действия шага честно отдал бы `low_confidence`
        // (прогон rmuslthv7: appvault_about → not_applicable).
        if (switchNode == null) {
            val ownDialog = ownDialogAction(step)
            if (ownDialog != null) {
                recycleNode(currentRoot)
                return ownDialog
            }
        }

        val tapTexts = tapFallbackTextsFor(step)
        // Гейт уверенности: keyword-match И переключатель (или tap-fallback) И screenMarkers.
        val screenRoot = currentRoot ?: service.rootInActiveWindow
        val screenText = ComponentVerifier.screenText(screenRoot)
        if (currentRoot == null) recycleNode(screenRoot)
        val decision = SemanticGate.decide(
            keywords = mergedSearchTexts,
            screenText = screenText,
            screenMarkers = SemanticCatalog.screenMarkers(step.id),
            switchFound = switchNode != null,
            hasTapFallback = tapTexts.isNotEmpty()
        )
        SemanticGate.log(step.id, decision)
        if (!decision.act) {
            recycleNode(switchNode)
            recycleNode(currentRoot)
            // Никаких угадываний: пропускаем шаг, ложные нажатия недопустимы.
            return Result(false, "low_confidence")
        }

        if (switchNode == null) {
            recycleNode(currentRoot)
            // Variant-aware фолбэк: на экранах без тумблера (Global: Google «Реклама»
            // с кнопкой «Удалить рекламный идентификатор») тапаем кнопку-действие.
            if (tapTexts.isNotEmpty()) return tapActionButton(step, tapTexts)
            return Result(false, "switch_not_found")
        }

        // Тумблер мог найтись ЗА нижней границей экрана (Mi Видео: строка «Онлайн-
        // рекомендации» в самом низу, bounds уходят под навбар) — тап по невидимой
        // области не переключает, шаг падал `verify_failed` (прогон rmua2sd7x).
        // Ненайденный тумблер обработан гейтом/фолбэком выше — здесь он не null.
        var targetSwitch: AccessibilityNodeInfo = switchNode
        for (attempt in 0 until SWITCH_FALLBACK_SCROLLS) {
            if (isFullyVisible(targetSwitch)) break
            if (cancelled) {
                recycleNode(targetSwitch); recycleNode(currentRoot)
                return Result(false, REASON_CANCELLED)
            }
            AppLog.i(
                TAG,
                "switch: scroll to off-screen row attempt ${attempt + 1}/$SWITCH_FALLBACK_SCROLLS " +
                    "for '${mergedSearchTexts.firstOrNull()}'"
            )
            scrollDownOnce()
            val scrolledRoot = service.rootInActiveWindow ?: break
            val again = findSwitchByText(scrolledRoot, mergedSearchTexts)
            recycleNode(scrolledRoot)
            if (again != null && again !== targetSwitch) {
                recycleNode(targetSwitch)
                targetSwitch = again
            }
        }

        // Состояние читается у АКТУАЛЬНОГО узла (после прокрутки это может быть
        // другой экземпляр той же строки).
        val hit = SwitchFinder.describe(targetSwitch, mergedSearchTexts.first())
        val isChecked = hit.checkedBefore
        val text = hit.label
        val desc = hit.desc
        val bounds = hit.bounds

        if (isChecked == step.targetChecked) {
            // Доказательство вердикта: подпись узла, его рамка и состояние маркеров экрана.
            // Без этого «уже выключено» неотличимо от ложного успеха (прогон rmuk44un7).
            val markers = SemanticCatalog.screenMarkers(step.id)
            val markerState = when {
                markers.isEmpty() -> "none"
                currentRoot == null -> "unknown"
                else -> {
                    val screenText = ComponentVerifier.screenText(currentRoot)
                    if (markers.any { TextMatcher.normalizedContains(screenText, it) }) "ok" else "absent"
                }
            }
            StepDiagnostics.note(
                step.id, "VERDICT",
                "already_" + (if (step.targetChecked) "done" else "off") +
                    " checked=" + isChecked +
                    " label=" + text + " bounds=[" + bounds.left + "," + bounds.top + "," +
                    bounds.right + "," + bounds.bottom + "] markers=" + markerState
            )
            recycleNode(targetSwitch); recycleNode(currentRoot)
            // Дополнительные строки варианта НЕ зависят от главного тумблера: у Mi Music
            // главный («Показывать рекламу») часто уже выключен, а «Персональные
            // рекомендации» — нет; прежний ранний return оставлял их включёнными.
            runExtraTargets(
                            step,
                            ReverseExtras.orderFor(
                                SemanticCatalog.extraTargetsAfterMain(step.id),
                                reverseCtx != null
                            )
                        )
            return Result(true, if (step.targetChecked) "already_done" else "already_off")
        }

        // checked_before фиксируется в снапшоте отката в момент тумблера (блок 6).
        // ROM может ЗАБЛОКИРОВАТЬ тумблер (MIUI: «Показывать уведомления» Ленты
        // виджетов — `enabled=false` у строки, дамп appvault_notif_disabled): тапать
        // бессмысленно, шаг не выполнить — честный skip вместо verify_failed.
        val tapRow = clickableAncestorOrSelf(targetSwitch) ?: targetSwitch
        val toggleEnabled = targetSwitch.isEnabled || tapRow.isEnabled
        if (tapRow !== targetSwitch) recycleNode(tapRow)
        if (!toggleEnabled) {
            // ROM заблокировал тумблер, но состояние УЖЕ целевое (уведомления Ленты
            // выключены системой, дамп appvault_notif_disabled): цель достигнута —
            // честный already_off, а не skip «нет на устройстве» (прогон rmuwvcqiw:
            // notif_appvault skipped при уже выключенных уведомлениях).
            if (isChecked == step.targetChecked) {
                AppLog.i(
                    TAG,
                    "switch disabled by rom but already in target state for ${step.id} " +
                        "checked=$isChecked target=${step.targetChecked}"
                )
                StepDiagnostics.note(
                    step.id,
                    "APPLICABILITY",
                    "switch_disabled_already_target checked=$isChecked target=${step.targetChecked}"
                )
                recycleNode(targetSwitch); recycleNode(currentRoot)
                return Result(true, if (step.targetChecked) "already_done" else "already_off")
            }
            AppLog.w(
                TAG,
                "switch disabled by rom for ${step.id} — switch_disabled " +
                    "checked=$isChecked target=${step.targetChecked}"
            )
            StepDiagnostics.note(
                step.id,
                "APPLICABILITY",
                "switch_disabled checked=$isChecked target=${step.targetChecked}"
            )
            recycleNode(targetSwitch); recycleNode(currentRoot)
            return Result(false, SWITCH_DISABLED_BY_ROM)
        }
        recordCheckedBefore(step.id, isChecked)

        // S2: резерв бюджета на тап+verify. Если остатка мало — не тапаем вслепую:
        // шаг падает с причиной budget_exhausted вместо глухого timeout.
        if (remainingBudgetMs() < TOGGLE_BUDGET_RESERVE_MS) {
            AppLog.w(
                TAG,
                "budget exhausted before toggle: step=${step.id} remaining=${remainingBudgetMs()}ms"
            )
            StepDiagnostics.note(
                step.id, "TOGGLE", "budget_exhausted remaining=${remainingBudgetMs()}ms"
            )
            recycleNode(targetSwitch); recycleNode(currentRoot)
            return Result(false, "budget_exhausted")
        }

        if (!tapNode(targetSwitch)) {
            recycleNode(targetSwitch); recycleNode(currentRoot)
            return Result(false, "tap_failed")
        }
        recycleNode(targetSwitch); recycleNode(currentRoot)

        // Диалог MIUI после тапа появляется за ~0.7 с, но если состояние уже целевое и
        // диалога нет — ждать нечего: опрос с ранним выходом вместо фиксированной паузы.
        // A2: результат ожидания больше НЕ игнорируется. Эффекта нет — один координатный
        // повтор по центру узла (непрошедший клик при валидных bounds, прогон rldmy9x8y:
        // `via=parent depth=2`, диалог не появился, тумблер остался включённым).
        val effect = awaitToggleEffect(step, mergedSearchTexts)
        if (effect == ToggleEffect.NONE && !cancelled) {
            AppLog.w(TAG, "toggle tap no effect: step=${step.id} — one coordinate retry")
            StepDiagnostics.note(step.id, "TOGGLE", "tap_no_effect retry")
            if (retryToggleTapOnce(step, mergedSearchTexts) == ToggleEffect.NONE) {
                StepDiagnostics.note(step.id, "TOGGLE", "tap_no_effect after retry")
                // A3: снимок момента, когда ожидаемый диалог так и не появился.
                captureMissingDialogSnapshot(step, REASON_TAP_NO_EFFECT)
            }
        }
        // Диалог-заглушка MIUI сразу после тапа (Карусель обоев: «Нет, спасибо» / «Хорошо»):
        // отказ — часть шага, иначе тумблер остаётся включённым и шаг падает verify_failed.
        tapToggleDeclineIfNeeded(step)
        // Второй вариант того же диалога: экран-опрос «Ваше мнение важно для нас» — кнопки
        // отказа в нём нет, закрывается BACK'ом или отправкой нейтрального ответа (rmuu7xcch).
        handleFeedbackSurveyIfNeeded(step, mergedSearchTexts)
        postToggleConfirm(
            step,
            mergedSearchTexts,
            dialogObserved = effect == ToggleEffect.DIALOG_PRESENT
        )?.let { return it }

        // П.3: Дополнительные переключатели. В списке лежат переводы одной и той же строки
        // на все локали: поиск тумблера по отсутствующей на экране подписи — это полный
        // обход дерева на каждую локаль (Mi Music: 5 бесполезных проходов ≈ 4 с из бюджета
        // шага, прогон rmuef7nbf — шаг завершился timeout). Фильтруем по тексту экрана.
        val mergedAdditionalToggles =
            AdaptiveCatalog.mergeAdditionalToggles(service, step.id, step.additionalToggles)
        if (mergedAdditionalToggles.isNotEmpty()) {
            val screenText = currentScreenText()
            for (toggleText in mergedAdditionalToggles) {
                if (cancelled) break
                if (!TextMatcher.normalizedContains(screenText, toggleText)) continue
                val addRoot = service.rootInActiveWindow ?: continue
                val addNode = findSwitchByText(addRoot, listOf(toggleText))
                if (addNode != null && SwitchFinder.isChecked(addNode) != step.targetChecked) {
                    tapNode(addNode)
                    recycleNode(addNode); recycleNode(addRoot)
                    // Доп. тумблер применяется не мгновенно: короткий опрос фактического
                    // состояния вместо фиксированных 400 мс (ранний выход по факту).
                    waitFor(
                        stepId = step.id,
                        reason = WAIT_VERIFY_STATE,
                        timeoutMs = 400L,
                        pollMs = WAIT_POLL_FAST_MS
                    ) {
                        val r = service.rootInActiveWindow
                        val n = r?.let { findSwitchByText(it, listOf(toggleText)) }
                        val ok = n != null && SwitchFinder.isChecked(n) == step.targetChecked
                        recycleNode(n); recycleNode(r)
                        ok
                    }
                } else {
                    recycleNode(addNode); recycleNode(addRoot)
                }
            }
        }

        // Вариант каталога может требовать второй экран (Браузер: «Показывать рекламу»
        // → назад → «Персональные рекомендации»).
        runExtraTargets(
                            step,
                            ReverseExtras.orderFor(
                                SemanticCatalog.extraTargetsAfterMain(step.id),
                                reverseCtx != null
                            )
                        )

        // Диалоги-заглушки после тумблера (Карусель: «Нет, спасибо»).
        handleConsentWalls(step)

        // Вердикт с обоими состояниями: checked_before взят в момент тумблера (он же уходит
        // в снапшот отката), checked_after — фактическое чтение после тапа. Строка исчезает
        // вместе с функцией (норм для этих экранов), поэтому при null подставляем ПОСЛЕДНЕЕ
        // фактически прочитанное состояние ([lastReadSwitchState]): иначе вердикт терял факт
        // (ux_program/browser_sys, прогон rmuu1hsq6: `checked_after=null`).
        val afterState = readSwitchState(step) ?: lastReadSwitchState
        StepDiagnostics.note(
            step.id,
            "VERDICT",
            "toggled checked_before=$isChecked checked_after=$afterState" +
                " label='$text' bounds=[${bounds.left},${bounds.top},${bounds.right},${bounds.bottom}]" +
                " markers=ok"
        )
        AppLog.i(
            TAG,
            "toggled: text='$text' desc='$desc' bounds=[${bounds.left},${bounds.top},${bounds.right},${bounds.bottom}] step=${step.id}"
        )
        
        return Result(true, "toggled")
    }

    /**
     * Подтверждение повторной авторизации msa в откате.
     *
     * Стена согласия принимается штатным обработчиком [handleConsentWalls]: тап согласия —
     * именно то, чего требует возврат; в форварде этот же тап включил бы msa против цели шага,
     * поэтому ветка существует только для отката. Успех — исключительно фактическое целевое
     * состояние тумблера: «диалог закрылся» доказательством не считается (см.
     * [confirmDelayedRevoke]). Не приняли — честный [REASON_CONSENT_NOT_CONFIRMED], а не
     * `revoke_not_confirmed`: диалога отзыва в этом направлении не существует.
     */
    private suspend fun confirmReverseConsent(
        step: SimpleSteps.Step,
        switchTexts: List<String>
    ): Boolean {
        repeat(REVERSE_CONSENT_ATTEMPTS) { attempt ->
            if (cancelled) return false
            if (msaSwitchInTargetState(step, switchTexts)) return true
            // Адресное согласие ДО generic-обработчика: MIUI показывает диалог
            // «Предоставление разрешения» с кнопками «Выход»/«Согласен», а generic-политика
            // жмёт отрицательную кнопку (для неё это закрытие чужого диалога). В откате
            // нужен именно положительный ответ — иначе msa остаётся выключенным
            // (прогон 25.10: откат msa → consent_not_confirmed → каскад
            // folder_recommendations).
            val accepted = tapReverseConsentAccept(step)
            val walls = if (accepted) 0 else handleConsentWalls(step)
            StepDiagnostics.note(
                step.id,
                "CONSENT",
                "reverse_consent attempt=${attempt + 1} accepted=$accepted walls=$walls"
            )
            delay(REVERSE_CONSENT_SETTLE_MS)
        }
        return msaSwitchInTargetState(
            step,
            switchTexts,
            timeoutMs = REVERSE_CONSENT_STATE_WAIT_MS
        )
    }

    /**
     * Кнопка согласия стены в ОТКАТЕ (msa: возврат доступа, а не отзыв).
     *
     * Набор кнопок — данные варианта ([SemanticCatalog.reverseConsentTexts]); тап делается
     * только когда на экране диалог и найдена именно КНОПКА (см. [findDialogConfirmButton]).
     * Успех тапа ничего не доказывает: вызывающий подтверждает целевое состояние тумблера.
     */
    private suspend fun tapReverseConsentAccept(step: SimpleSteps.Step): Boolean {
        val texts = SemanticCatalog.reverseConsentTexts(step.id)
        if (texts.isEmpty()) return false
        val root = runCatching { service.rootInActiveWindow }.getOrNull() ?: return false
        val isDialog = runCatching { ConsentWallHandler.isAlertDialog(root) }.getOrDefault(false)
        val button = if (isDialog) findDialogConfirmButton(root, texts) else null
        val tapped = button != null && tapNode(button)
        recycleNode(button)
        recycleNode(root)
        if (tapped) {
            AppLog.i(TAG, "reverse consent: accepted for ${step.id}")
            StepDiagnostics.note(step.id, "CONSENT", "reverse_consent_accept tapped")
            delay(REVERSE_CONSENT_SETTLE_MS)
        }
        return tapped
    }

    /**
     * Пост-тап подтверждение переключения. Для DELAYED_CONFIRM (msa) диалог отсчёта
     * перекрывает экран, тумблер исчезает из дерева, а правило честности verify
     * («узла нет» при видимом confirm-тексте = провал) роняло шаг `verify_failed`
     * ещё ДО попытки отозвать. Поэтому для msa сначала подтверждаем отзыв, и только
     * его провал — `revoke_not_confirmed` (прогон rmupuud3s). Для остальных шагов
     * порядок прежний: подтверждение → verify (+один retry) → финальное подтверждение.
     * Возвращает null, если шаг можно продолжать (extra targets).
     */
    internal suspend fun postToggleConfirm(
        step: SimpleSteps.Step,
        texts: List<String>,
        /**
         * Направление прогона. В откате msa идёт к включению: там стена согласия, а не диалог
         * отзыва. Параметр открыт для теста обеих ветвей; продакшн-вызовы используют умолчание.
         */
        reverse: Boolean = reverseCtx != null,
        /**
         * Окно эффекта тапа уже наблюдало диалог шага (A2): фаза появления в подтверждении
         * не повторяет то же ожидание, иначе шаг платит 2+2 с за один и тот же диалог.
         */
        dialogObserved: Boolean = false
    ): Result? {
        if (SemanticCatalog.sequenceKind(step.id) == SemanticCatalog.SequenceKind.DELAYED_CONFIRM) {
            // msa: кнопка отзыва активна только после отсчёта; verify внутри самого
            // подтверждения (по состоянию тумблера ИЛИ по закрытию диалога).
            if (reverse) {
                // Откат: диалога отзыва с отсчётом не существует — MIUI просит согласие
                // («Предоставление разрешения … Политика конфиденциальности»). Прогон
                // rmvh7h6xq: 12 с ожидания диалога отзыва и `revoke_not_confirmed` при
                // стене согласия на экране.
                return if (confirmReverseConsent(step, texts)) {
                    null
                } else {
                    Result(false, REASON_CONSENT_NOT_CONFIRMED)
                }
            }
            if (!confirmDelayedRevoke(step, confirmTextsFor(step), texts, dialogObserved)) {
                return Result(false, lastRevokeReason)
            }
            return null
        }
        // Диалог подтверждения появляется сразу после тапа («Отключение Ленты виджетов:
        // Вы не сможете использовать Ленту виджетов… Отключить её?» — дамп owner_06).
        // Подтверждаем ДО проверки состояния, иначе verify не видит переключения и шаг
        // уходит в retry → verify_failed.
        if (tapConfirmIfNeeded(step) == ConfirmOutcome.FAILED) {
            return Result(false, "confirm_not_closed")
        }
        if (!verifySwitchState(step, texts)) {
            val retryRoot = service.rootInActiveWindow ?: return Result(false, "no_root_window")
            val retryNode = findSwitchByText(retryRoot, texts)
            if (retryNode != null) tapNode(retryNode)
            recycleNode(retryNode); recycleNode(retryRoot)
            // Повторный тап: ждём факт состояния, а не фиксированные 600 мс.
            waitFor(
                stepId = step.id,
                reason = WAIT_VERIFY_STATE,
                timeoutMs = CONFIRM_RETRY_MS,
                pollMs = WAIT_POLL_FAST_MS
            ) { switchReachedTarget(step, texts) }
            tapToggleDeclineIfNeeded(step)
            // Опрос «Ваше мнение важно для нас» появляется и на повторном тапе.
            handleFeedbackSurveyIfNeeded(step, texts)
            if (tapConfirmIfNeeded(step) == ConfirmOutcome.FAILED) {
                return Result(false, "confirm_not_closed")
            }
            if (!verifySwitchState(step, texts)) return Result(false, "verify_failed")
        }
        // Незакрытый после тапа диалог — провал шага, а не «почти получилось»:
        // открытый диалог уносит следующий шаг в чужой экран. Состояние уже
        // подтверждено, поэтому проверка идёт быстрым режимом (диалога нет — не ждём).
        if (tapConfirmIfNeeded(step, confirmTextsFor(step), ConfirmMode.QUICK) == ConfirmOutcome.FAILED) {
            return Result(false, "confirm_not_closed")
        }
        return null
    }

    /**
     * Фолбэк для экранов без переключателя: тапает кликабельную кнопку-действие
     * (например, «Удалить рекламный идентификатор» на Google-экране «Реклама»)
     * и обрабатывает подтверждение. Вызывается только когда тумблер не найден
     * и настроены tapFallbackTexts.
     */
    /**
     * Свой диалог подтверждения вместо тумблера — действие шага (appvault_about:
     * «О ленте виджетов» → «Отключить службы?» → «Отключить»). Возвращает результат,
     * если диалог найден на СВОЁМ экране (маркеры шага) и обработан; иначе null —
     * вызывающий идёт обычным путём. Чужой диалог с теми же словами не трогаем.
     */
    private suspend fun ownDialogAction(step: SimpleSteps.Step): Result? {
        val confirmTexts = confirmTextsFor(step)
        if (confirmTexts.isEmpty()) return null
        val root = service.rootInActiveWindow ?: return null
        val screenText = ComponentVerifier.screenText(root)
        val dialogButton = findDialogConfirmButton(root, confirmTexts)
        recycleNode(dialogButton); recycleNode(root)
        if (dialogButton == null) return null
        val markers = SemanticCatalog.screenMarkers(step.id)
        if (markers.isNotEmpty() &&
            markers.none { TextMatcher.normalizedContains(screenText, it) }
        ) {
            AppLog.w(TAG, "step ${step.id}: own confirm dialog on a foreign screen — not our action")
            return null
        }
        when (tapConfirmIfNeeded(step, confirmTexts)) {
            ConfirmOutcome.FAILED -> return Result(false, "confirm_not_closed")
            ConfirmOutcome.ABSENT -> return null
            ConfirmOutcome.CLOSED -> Unit
        }
        // checked_before для этого пути недоступен по построению: в диалог входят только
        // тогда, когда тумблер не найден по тем же текстам и тому же корню
        // (mergedSearchTexts == searchTextsFor(step)) — читать до тапа нечего. Откат берёт
        // инверсию targetChecked (R1); фиксируем факт, чтобы это не выглядело пропуском.
        StepDiagnostics.note(step.id, "VERDICT", "checked_before=unavailable dialog=confirm")
        // Фактическое чтение вместо предположения: «диалог закрылся» ≠ «настройка применена».
        // Разведка 08.10 на устройстве: personalized_service_slide остаётся в дереве и сразу
        // после «Отключить» читается checked=false. Узел исчез — MIUI убирает тумблер у
        // выключенной услуги: вердикт dialog_closed_unverified (не фейл — иначе шаг падал бы
        // там, где сейчас проходит). Тумблер виден и НЕ в целевом состоянии — честный провал.
        val actual = readSwitchState(step)
        when {
            actual == null -> {
                AppLog.i(TAG, "step ${step.id}: диалог закрыт, узел тумблера не читается — unverified")
                StepDiagnostics.note(
                    step.id, "VERDICT", "toggled via_dialog=1 checked_after=dialog_closed_unverified"
                )
            }
            actual == step.targetChecked -> {
                AppLog.i(TAG, "step ${step.id}: own confirm dialog confirmed — step action done")
                StepDiagnostics.note(step.id, "VERDICT", "toggled via_dialog=1 checked_after=$actual")
            }
            else -> {
                AppLog.w(
                    TAG,
                    "step ${step.id}: диалог подтверждения не привёл тумблер к цели (actual=$actual)"
                )
                StepDiagnostics.note(step.id, "VERDICT", "dialog_wrong_state actual=$actual")
                return Result(false, "verify_failed")
            }
        }
        return Result(true, "toggled")
    }

    private suspend fun tapActionButton(step: SimpleSteps.Step, tapTexts: List<String>): Result {
        val node = findClickableByTextWithScroll(tapTexts)
            ?: return Result(false, "switch_not_found")
        if (!tapNode(node)) {
            recycleNode(node)
            return Result(false, "tap_failed")
        }
        recycleNode(node)
        // Кнопка-действие может открыть свой диалог сразу: короткий опрос вместо паузы.
        waitFor(
            stepId = step.id,
            reason = WAIT_DIALOG_APPEAR,
            timeoutMs = CONFIRM_RETRY_MS,
            pollMs = WAIT_POLL_FAST_MS
        ) { dialogConfirmButtonVisible(step) }
        if (tapConfirmIfNeeded(step) == ConfirmOutcome.FAILED) {
            return Result(false, "confirm_not_closed")
        }
        return Result(true, "tapped_fallback")
    }

    /**
     * Дополнительные цели варианта в порядке каталога. Сбой цели не меняет вердикт шага,
     * но обязан быть виден в логе и диагностике: молчаливого «всё ок» не бывает.
     */
    private suspend fun runExtraTargets(
        step: SimpleSteps.Step,
        targets: List<SemanticCatalog.ExtraTarget>
    ) {
        // Порядок группы виден в логе: приёмка сверяет его с правилом «в откате порядок внутри
        // группы обратный, фазы как в форварде» (beforeMain -> главный -> afterMain).
        AppLog.i(
            TAG,
            "extra group step=${step.id} reverse=${reverseCtx != null} count=${targets.size} " +
                "order=" + targets.joinToString(",") { it.itemTexts.firstOrNull() ?: "?" }
        )
        for (target in targets) {
            if (cancelled) return
            if (!executeExtraTarget(step, target)) {
                AppLog.w(
                    TAG,
                    "extra target failed step=" + step.id + " text=" + target.itemTexts.firstOrNull()
                )
                StepDiagnostics.note(
                    step.id,
                    "EXTRA",
                    "target_failed text=" + target.itemTexts.firstOrNull()
                )
            }
        }
    }

    /**
     * Фактическое состояние дополнительной цели после тапа. Строка, исчезнувшая с экрана
     * (карусель выключена — зависимая строка пропала), считается достигнутой целью.
     */
    private suspend fun verifyExtraTargetState(
        target: SemanticCatalog.ExtraTarget,
        texts: List<String> = target.itemTexts,
        /** Строка была найдена до тапа: её исчезновение после тапа = цель достигнута. */
        foundBeforeTap: Boolean = true
    ): Boolean {
        repeat(SWITCH_VERIFY_ATTEMPTS) { attempt ->
            if (attempt > 0) delay(SWITCH_VERIFY_RETRY_DELAY_MS)
            val root = service.rootInActiveWindow ?: return false
            // Только настоящий переключатель: узел-омоним `android:id/title`
            // (браузер «Безопасность») не тумблер, и его состояние не считается.
            val node = findSwitchByText(root, texts)?.takeIf { isSwitchLike(it) }
            val state = node?.let { SwitchFinder.isChecked(it) }
            recycleNode(node); recycleNode(root)
            if (state == target.targetChecked) return true
            // Пропавшая строка = цель достигнута ТОЛЬКО если она была до тапа; иначе
            // это снова «не нашли, а отчитались успехом» (прогон rmuod5cmm).
            if (state == null && foundBeforeTap) return true
        }
        return false
    }

    /**
     * Кнопка-отказа диалога, который оболочка показывает ПОСЛЕ главного тумблера
     * (Карусель обоев: «Нет, спасибо»). Тапается только кнопка из
     * [SemanticCatalog.toggleDeclineTexts]: «Хорошо» не нажимаем никогда.
     */
    private suspend fun tapToggleDeclineIfNeeded(step: SimpleSteps.Step) {
        val texts = SemanticCatalog.toggleDeclineTexts(step.id)
        if (texts.isEmpty()) return
        // Опрос, а не серия фиксированных пауз: диалог «Нет, спасибо» появляется за
        // ~0.8 с (прогон rmuvijbl1), и выход идёт сразу по найденной кнопке.
        var tapped = false
        val budget = maxOf(0L, remainingBudgetMs() - 1000L)
        waitFor(
            stepId = step.id,
            reason = WAIT_DECLINE_DIALOG,
            timeoutMs = minOf(TOGGLE_DECLINE_WAIT_MS, budget),
            pollMs = WAIT_POLL_SLOW_MS
        ) {
            val root = service.rootInActiveWindow
            val node = root?.let { findClickableByText(it, texts) }
            if (root != null) recycleNode(root)
            if (node == null) return@waitFor false
            val label = buttonLabel(node)
            val ok = tapNode(node)
            recycleNode(node)
            AppLog.i(TAG, "toggle decline: tapped " + label + " ok=" + ok + " step=" + step.id)
            if (ok) tapped = true
            ok
        }
        if (!tapped) AppLog.i(TAG, "toggle decline: dialog not found for " + step.id)
        else delay(CONFIRM_SETTLE_MS)
    }

    /**
     * Экран-опрос «Ваше мнение важно для нас» (Карусель обоев, MIUI 13). После тапа
     * главного тумблера MIUI открывает WebView-опрос («Почему вы хотите выключить
     * Карусель обоев?», радиокнопки, кнопка «Отправить»), кнопки «Нет, спасибо» в нём
     * нет — [tapToggleDeclineIfNeeded] его не закрывал, и шаг падал verify_failed
     * (прогон rmuu7xcch, дамп diagnostic_snapshot_carousel_1791142475741.json).
     *
     * Порядок: BACK (безопасен, только если экран карусели на месте и тумблер УЖЕ
     * применён) → фиксированный нейтральный радио-пункт + «Отправить». Возвращает true,
     * если опрос опознан; вердикт по-прежнему пишет основной путь verify.
     */
    internal suspend fun handleFeedbackSurveyIfNeeded(
        step: SimpleSteps.Step,
        texts: List<String>
    ): Boolean {
        val markers = SemanticCatalog.feedbackDialogMarkers(step.id)
        if (markers.isEmpty()) return false
        if (!feedbackSurveyVisible(markers)) return false
        StepDiagnostics.note(step.id, "FEEDBACK", "survey detected")
        AppLog.i(TAG, "feedback: survey detected step=${step.id}")

        // 1) BACK: закрывает опрос, если он отдельным экраном над настройками карусели.
        //    Только после этого проверяем тумблер: BACK, закрывший опрос без применения
        //    настройки (или увёдший с экрана), успехом не считается.
        pressBack()
        if (awaitFeedbackGone(markers)) {
            if (verifySwitchState(step, texts)) {
                StepDiagnostics.note(step.id, "FEEDBACK", "closed=back")
                AppLog.i(TAG, "feedback: closed via back step=${step.id}")
                return true
            }
            AppLog.w(TAG, "feedback: back closed survey but switch not applied step=${step.id}")
            StepDiagnostics.note(step.id, "FEEDBACK", "back_without_apply")
            // Повторный тап возвращает опрос: без него отправлять ответ нечему.
            val root = service.rootInActiveWindow
            val node = root?.let { findSwitchByText(it, texts)?.takeIf { s -> isSwitchLike(s) } }
            if (root != null) recycleNode(root)
            if (node != null) {
                tapNode(node)
                recycleNode(node)
                // Ждём возврата опроса (ранний выход), а не слепые 600 мс.
                waitFor(
                    stepId = step.id,
                    reason = WAIT_DIALOG_APPEAR,
                    timeoutMs = CONFIRM_RETRY_MS,
                    pollMs = WAIT_POLL_FAST_MS
                ) { feedbackSurveyVisible(markers) }
            }
        }
        if (!feedbackSurveyVisible(markers)) return true

        // 2) Фиксированный нейтральный пункт + «Отправить»: без отправки MIUI опрос не
        //    закрывает, и настройка не применяется.
        val picked: String? = SemanticCatalog.feedbackRadioTexts(step.id).firstOrNull { radio ->
            val root = service.rootInActiveWindow ?: return@firstOrNull false
            val node = findClickableByText(root, listOf(radio))
            recycleNode(root)
            if (node == null) return@firstOrNull false
            val tapped = tapNode(node)
            recycleNode(node)
            tapped
        }
        if (picked == null) {
            StepDiagnostics.note(step.id, "FEEDBACK", "radio_not_found")
            AppLog.w(TAG, "feedback: neutral radio not found step=${step.id}")
            return true
        }
        delay(CONFIRM_SETTLE_MS)
        val submitRoot = service.rootInActiveWindow
        val submitNode = submitRoot?.let {
            findClickableByText(it, SemanticCatalog.feedbackSubmitTexts(step.id))
        }
        if (submitRoot != null) recycleNode(submitRoot)
        val submitted = submitNode != null && tapNode(submitNode)
        recycleNode(submitNode)
        StepDiagnostics.note(step.id, "FEEDBACK", "submitted=$submitted radio='$picked'")
        AppLog.i(TAG, "feedback: submitted=$submitted radio='$picked' step=${step.id}")
        if (submitted) awaitFeedbackGone(markers)
        return true
    }

    /** Экран-опрос виден на активном экране (маркеры варианта). */
    private fun feedbackSurveyVisible(markers: List<String>): Boolean {
        val screenText = currentScreenText()
        return screenText.isNotBlank() &&
            markers.any { TextMatcher.normalizedContains(screenText, it) }
    }

    /** Ждёт исчезновения экрана-опроса: true — опрос ушёл до дедлайна. */
    private suspend fun awaitFeedbackGone(markers: List<String>): Boolean {
        val budget = minOf(FEEDBACK_SURVEY_WAIT_MS, maxOf(0L, remainingBudgetMs() - 1000L))
        val deadline = System.currentTimeMillis() + budget
        while (!cancelled) {
            if (!feedbackSurveyVisible(markers)) return true
            if (System.currentTimeMillis() >= deadline) return false
            delay(FEEDBACK_SURVEY_POLL_MS)
        }
        return false
    }

    /**
     * Исход обработки диалога подтверждения. Смешивать «диалога не было» и «диалог
     * не закрылся» нельзя: второе означает провал шага ([Result] с
     * `confirm_not_closed`), открытый диалог уносит следующий шаг в чужой экран.
     */
    internal enum class ConfirmOutcome { ABSENT, CLOSED, FAILED }

    /**
     * Режим обработки диалога подтверждения.
     * - [APPEAR] — ждём появления кнопки коротким окном с ранним выходом;
     * - [QUICK] — только «диалог не остался открытым»: вызывается уже после
     *   подтверждённого состояния, слепых пауз не делает вовсе.
     */
    internal enum class ConfirmMode { APPEAR, QUICK }

    /**
     * Тапает кнопку подтверждения диалога, если он появился (confirmTexts шага).
     *
     * Правила:
     * - кнопка ищется по СВОЕЙ подписи ([findDialogConfirmButton]: точное совпадение
     *   подписи узла, затем button-роль) — заголовок диалога («Отключить
     *   рекомендации?») кнопкой не считается;
     * - узел без собственной подписи (контейнер диалога) НЕ тапается: слепой тап по его
     *   центру диалог не закрывает, зато даёт ложное «подтверждено» (прогон rmulhb4yq:
     *   `confirm: tapped 'null'` ×2) — пишем `confirm: label unresolved`;
     * - не вышло с первого раза — ровно один повтор, затем честный провал;
     * - диалог, оставшийся открытым после тапа, — тоже провал.
     */
    private suspend fun tapConfirmIfNeeded(step: SimpleSteps.Step): ConfirmOutcome =
        tapConfirmIfNeeded(step, confirmTextsFor(step))

    /**
     * То же, но с явным набором кнопок подтверждения: диалог бывает у ОТДЕЛЬНОЙ цели
     * шага («Проведите вправо по Экрану блокировки» → «Выключить карусель экрана
     * блокировки?» → «Подтвердить»), и его кнопки не совпадают с confirmTexts шага.
     * [mode] = [ConfirmMode.QUICK] — только «диалог не остался открытым» (после
     * подтверждённого состояния проверка не ждёт появления диалога).
     */
    private suspend fun tapConfirmIfNeeded(
        step: SimpleSteps.Step,
        texts: List<String>,
        mode: ConfirmMode = ConfirmMode.APPEAR
    ): ConfirmOutcome {
        // У DELAYED_CONFIRM (msa) свой путь: кнопка активируется только после отсчёта,
        // здесь она не кликабельна и только жгла бы повторы.
        if (SemanticCatalog.sequenceKind(step.id) == SemanticCatalog.SequenceKind.DELAYED_CONFIRM) {
            return ConfirmOutcome.ABSENT
        }
        val mergedConfirmTexts = texts.filter { it.isNotBlank() }.distinct()
        if (mergedConfirmTexts.isEmpty()) return ConfirmOutcome.ABSENT
        // Окно появления кнопки: диалог MIUI отрисовывается за ~0.7 с, поэтому
        // каталогный confirmWaitMs остаётся верхним лимитом, а выход идёт сразу по
        // найденной кнопке. Слепой delay(confirmWaitMs) убран: без диалога он жёг
        // 2.5 с на каждом шаге (прогон rmuvijbl1, security_sys).
        val catalogWait = SemanticCatalog.confirmWaitMs(step.id, step.confirmWaitMs)
        val appearWindow = if (mode == ConfirmMode.QUICK) {
            CONFIRM_QUICK_WAIT_MS
        } else {
            minOf(catalogWait.takeIf { it > 0L } ?: CONFIRM_APPEAR_WAIT_MS, CONFIRM_APPEAR_WAIT_MS)
        }.coerceAtLeast(0L)
        val attempts = if (mode == ConfirmMode.QUICK) 1 else CONFIRM_ATTEMPTS
        for (attempt in 1..attempts) {
            if (cancelled) return ConfirmOutcome.ABSENT
            val appeared = waitFor(
                stepId = step.id,
                reason = WAIT_DIALOG_APPEAR,
                timeoutMs = appearWindow,
                pollMs = WAIT_POLL_MS
            ) { dialogConfirmButtonVisible(step, mergedConfirmTexts) }
            if (!appeared) {
                // Диалога нет вовсе — это не провал: у большинства шагов подтверждения
                // не бывает (QUICK-режим вызывается после уже подтверждённого состояния).
                AppLog.i(TAG, "confirm: dialog not found step=${step.id}")
                return ConfirmOutcome.ABSENT
            }
            val confirmRoot = service.rootInActiveWindow
            val confirmNode = findDialogConfirmButton(confirmRoot, mergedConfirmTexts)
            if (confirmRoot != null) recycleNode(confirmRoot)
            if (confirmNode == null) {
                // Кнопка ушла между чтениями: для QUICK это и есть «диалог закрыт».
                if (mode == ConfirmMode.QUICK) return ConfirmOutcome.CLOSED
                continue
            }
            val label = buttonLabel(confirmNode)
            if (label == null) {
                recycleNode(confirmNode)
                AppLog.w(TAG, "confirm: label unresolved step=${step.id} attempt=$attempt")
                StepDiagnostics.note(step.id, "CONFIRM", "label_unresolved attempt=$attempt")
                continue
            }
            val tapped = tapNode(confirmNode)
            recycleNode(confirmNode)
            AppLog.i(TAG, "confirm: tapped '$label' ok=$tapped step=${step.id}")
            if (!tapped) continue
            // Закрытие диалога: короткий опрос с двумя подтверждающими чтениями
            // вместо фиксированной паузы settle.
            val gone = waitFor(
                stepId = step.id,
                reason = WAIT_UI_SETTLE,
                timeoutMs = CONFIRM_QUICK_WAIT_MS,
                pollMs = WAIT_POLL_FAST_MS,
                confirmations = WAIT_CONFIRM_READS
            ) { !dialogConfirmButtonVisible(step, mergedConfirmTexts) }
            if (gone) return ConfirmOutcome.CLOSED
            AppLog.w(TAG, "confirm: dialog still open after tap step=${step.id}")
            StepDiagnostics.note(step.id, "CONFIRM", "still_open after_tap attempt=$attempt")
        }
        return ConfirmOutcome.FAILED
    }

    // internal — для тестируемости (SimpleRunnerVerifyTest).
    internal suspend fun verifySwitchState(step: SimpleSteps.Step, texts: List<String>): Boolean {
        // MIUI применяет состояние не мгновенно (App Vault: тумблер отрисовался
        // включённым ещё мгновение после тапа — шаг рапортовал verify_failed, прогон
        // rmuh2vb1r): первое чтение идёт СРАЗУ после тапа, затем быстрые проверки по
        // 250 мс — ранний выход на первом же совпавшем состоянии.
        var vanishedStreak = 0
        var reads = 0
        val started = System.currentTimeMillis()
        val hit = UiWait.until(
            timeoutMs = SWITCH_VERIFY_RETRY_DELAY_MS * SWITCH_VERIFY_ATTEMPTS,
            pollMs = SWITCH_VERIFY_RETRY_DELAY_MS,
            isCancelled = { cancelled }
        ) {
            reads++
            when (readSwitchVerdict(step, texts)) {
                SwitchVerdict.REACHED -> true
                SwitchVerdict.VANISHED -> {
                    // «Строка исчезла» — важное состояние: нужно 2 чтения ПОДРЯД, иначе
                    // перекрывающий экран сбойный кадр засчитывается как применённая
                    // настройка (инвариант честности, прогон rmuslthv7).
                    vanishedStreak++
                    vanishedStreak >= WAIT_CONFIRM_READS
                }
                SwitchVerdict.PENDING -> {
                    vanishedStreak = 0
                    false
                }
            }
        }.hit
        if (!hit) AppLog.w(TAG, "verify: state not reached step=${step.id} reads=$reads")
        StepDiagnostics.wait(
            step.id,
            WAIT_VERIFY_STATE,
            System.currentTimeMillis() - started,
            hit,
            reads
        )
        return hit
    }

    /** Исход одного чтения состояния главного тумблера шага. */
    private enum class SwitchVerdict { REACHED, VANISHED, PENDING }

    /**
     * Одно чтение вердикта тумблера: состояние совпало с целевым ([SwitchVerdict.REACHED]),
     * строка исчезла на ЧИСТОМ целевом экране ([SwitchVerdict.VANISHED]) либо пока нет
     * ([SwitchVerdict.PENDING]).
     *
     * Тумблер исчезает из дерева, когда настройка применена: App Vault после
     * подтверждения «Отключить» оставляет строку, а CheckBox убирает (дамп
     * av_recheck.xml — в дереве ни CheckBox, ни Switch). Поэтому «узла нет» — успех
     * ТОЛЬКО без диалога подтверждения шага на экране; иначе это перекрытый диалогом
     * экран, и прежний `?: true` давал ложный toggled (прогон rmuod5cmm).
     */
    private fun readSwitchVerdict(step: SimpleSteps.Step, texts: List<String>): SwitchVerdict {
        val root = service.rootInActiveWindow
        if (root == null) {
            // Окно недоступно (переход активности): это не «применено», повторяем чтение.
            AppLog.w(TAG, "verify: no active window step=${step.id}")
            return SwitchVerdict.PENDING
        }
        val switchNode = findSwitchByText(root, texts)
        val actual = switchNode?.let { SwitchFinder.isChecked(it) }
        // Последнее фактически прочитанное состояние — факт для вердикта после применения
        // (когда строка ушла из дерева и финальное чтение даёт null).
        if (actual != null) lastReadSwitchState = actual
        val verdict = if (actual != null) {
            if (actual == step.targetChecked) SwitchVerdict.REACHED else SwitchVerdict.PENDING
        } else {
            val screenText = NodeTree.collectText(root)
            // Признаки ОТКРЫТОГО диалога: свой confirm шага, его кнопка-отказ и
            // стандартные негативные кнопки. Диалог перекрывает экран — значит
            // исчезновение узла это перекрытие, а не применённая настройка.
            val dialogTexts =
                confirmTextsFor(step) + SemanticCatalog.toggleDeclineTexts(step.id)
            val dialogVisible = dialogTexts.any {
                TextMatcher.normalizedContains(screenText, it)
            } || DIALOG_ACTION_TEXTS.any { TextMatcher.normalizedContains(screenText, it) }
            // Экран подтверждаем маркерами шага: без них «узел исчез» читается
            // на чужом экране (та же логика, что в lateVerify).
            val markers = SemanticCatalog.screenMarkers(step.id)
            val markersOk = markers.isEmpty() ||
                markers.any { TextMatcher.normalizedContains(screenText, it) }
            val vanished = !dialogVisible && markersOk
            AppLog.i(
                TAG,
                "verify: switch node gone row_vanished=$vanished dialog=$dialogVisible " +
                    "markers=$markersOk step=${step.id}"
            )
            if (vanished) SwitchVerdict.VANISHED else SwitchVerdict.PENDING
        }
        AppLog.i(
            TAG,
            "verify: state actual=$actual target=${step.targetChecked} " +
                "found=${switchNode != null} step=${step.id}"
        )
        recycleNode(switchNode); recycleNode(root)
        return verdict
    }

    /** Кнопка подтверждения диалога шага видна на активном экране (ранний выход ожиданий). */
    private fun dialogConfirmButtonVisible(
        step: SimpleSteps.Step,
        texts: List<String> = confirmTextsFor(step)
    ): Boolean {
        if (texts.isEmpty()) return false
        val root = service.rootInActiveWindow ?: return false
        val node = findDialogConfirmButton(root, texts)
        recycleNode(node)
        recycleNode(root)
        return node != null
    }

    /**
     * Тап по ЦЕНТРУ узла с подписью из [texts], даже если узел НЕ кликабелен: страницы
     * WebView (мастер Mi Apps «Mi фаны рекомендуют» → «Пропустить») отдают текст без
     * кликабельного предка, и обычный поиск кнопки их не видит. Узлы-маркеры
     * ([avoidTexts]) не тапаются; состояние узла (enabled) проверяется.
     */
    private suspend fun tapLabelCenterByTexts(
        texts: List<String>,
        avoidTexts: List<String>
    ): Boolean {
        if (texts.isEmpty()) return false
        val root = service.rootInActiveWindow ?: return false
        val wanted = texts.map { TextMatcher.normalize(it) }.filter { it.isNotEmpty() }
        val avoided = avoidTexts.map { TextMatcher.normalize(it) }
        val node = NodeTree.findInTree(root, predicate = { n ->
            val label = TextMatcher.normalize(
                n.text?.toString() ?: n.contentDescription?.toString().orEmpty()
            )
            label.isNotEmpty() && label in wanted && label !in avoided && n.isEnabled
        })
        recycleNode(root)
        if (node == null) {
            AppLog.w(TAG, "tap label: узел не найден texts=${texts.firstOrNull()}")
            return false
        }
        // Кнопки установки/обновления/скачивания не нажимаем НИКОГДА (инцидент
        // 06.10.2026: такой тап запустил пачку установок из магазина).
        val nodeLabel = buttonLabel(node)
        if (isInstallBlockedLabel(nodeLabel)) {
            AppLog.w(TAG, "tap label: blocked install/update button '$nodeLabel'")
            recycleNode(node)
            return false
        }
        lastDialogTapText = TextMatcher.normalize(nodeLabel.orEmpty())
        val tapped = tapNode(node)
        recycleNode(node)
        AppLog.i(TAG, "tap label: '${lastDialogTapText}' ok=$tapped (tap by center)")
        return tapped
    }

    /** Тумблер шага найден И его состояние равно целевому (ранний выход ожиданий). */
    private fun switchReachedTarget(step: SimpleSteps.Step, texts: List<String>): Boolean {
        val root = service.rootInActiveWindow ?: return false
        val node = findSwitchByText(root, texts)
        val ok = node != null && SwitchFinder.isChecked(node) == step.targetChecked
        recycleNode(node)
        recycleNode(root)
        return ok
    }

    /**
     * После тапа по цели варианта: диалог цели виден ЛИБО состояние цели уже
     * достигнуто (условие раннего выхода ожидания, заменяющего фиксированные 600 мс).
     */
    private fun extraTargetDialogOrState(
        target: SemanticCatalog.ExtraTarget,
        texts: List<String>
    ): Boolean {
        val root = service.rootInActiveWindow ?: return false
        val screenText = collectAllText(root)
        val dialogVisible = target.confirmTexts.isNotEmpty() &&
            target.confirmTexts.any { TextMatcher.normalizedContains(screenText, it) }
        val node = if (dialogVisible) null else findSwitchByText(root, texts)
        val stateOk = node != null && SwitchFinder.isChecked(node) == target.targetChecked
        recycleNode(node)
        recycleNode(root)
        return dialogVisible || stateOk
    }

    /**
     * Наблюдение эффекта тапа по тумблеру (A2): диалог шага ЛИБО целевое состояние строки.
     * Окно — [toggleEffectWindowMs] с ранним выходом по первому эффекту; опрос идёт общим
     * [waitFor], отдельного механизма ожидания не появляется.
     *
     * @return наблюдённый эффект; [ToggleEffect.NONE] — ни диалога, ни целевого состояния
     */
    private suspend fun awaitToggleEffect(
        step: SimpleSteps.Step,
        texts: List<String>
    ): ToggleEffect {
        var observed = ToggleEffect.NONE
        waitFor(
            stepId = step.id,
            reason = WAIT_DIALOG_APPEAR,
            timeoutMs = toggleEffectWindowMs(),
            pollMs = WAIT_POLL_FAST_MS
        ) {
            observed = readToggleEffect(step, texts)
            observed != ToggleEffect.NONE
        }
        return observed
    }

    /**
     * Окно эффекта: потолок [MSA_DIALOG_APPEAR_WAIT_MS] (число не новое), урезанный остатком
     * бюджета НАД резервом на тумблер и verify. Ранний выход держит фактическую цену окна
     * в районе 150–300 мс — 2 с ожидаются только когда эффекта нет вовсе.
     */
    internal fun toggleEffectWindowMs(): Long =
        minOf(MSA_DIALOG_APPEAR_WAIT_MS, budgetAboveReserveMs().coerceAtLeast(0L))

    /** Одно чтение эффекта: текст экрана (диалог шага) + состояние строки на чистом экране. */
    private fun readToggleEffect(step: SimpleSteps.Step, texts: List<String>): ToggleEffect {
        val root = service.rootInActiveWindow ?: return ToggleEffect.NONE
        val screenText = collectAllText(root)
        val dialogTexts = confirmTextsFor(step) + SemanticCatalog.toggleDeclineTexts(step.id)
        val dialogVisible = dialogTexts.any { TextMatcher.normalizedContains(screenText, it) }
        val node = if (dialogVisible) null else findSwitchByText(root, texts)
        val checked = node?.let { SwitchFinder.isChecked(it) }
        recycleNode(node)
        recycleNode(root)
        return toggleEffectOf(checked, step.targetChecked, dialogVisible)
    }

    /**
     * Один координатный повтор тапа по тумблеру (A2). Каждое условие — гейт, и все они
     * проверяются ДО тапа:
     * 1) на экране диалог шага — повтора нет: тап сквозь диалог запрещён (диалог затем
     *    обрабатывает штатный обработчик стен/подтверждения);
     * 2) строки нет — повтора нет: исчезнувшая строка не «почти получилось»;
     * 3) bounds непригодны — повтора нет: центр вне реального дисплея;
     * 4) повтор ровно один: второго вызова в шаге нет.
     *
     * Заблокированный ROM тумблер сюда не доходит: гейт [SWITCH_DISABLED_BY_ROM] стоит выше
     * по потоку, в откате он тот же (цель берётся из снапшота).
     */
    internal suspend fun retryToggleTapOnce(
        step: SimpleSteps.Step,
        texts: List<String>
    ): ToggleEffect {
        val root = service.rootInActiveWindow ?: return ToggleEffect.NONE
        val screenText = collectAllText(root)
        val dialogTexts = confirmTextsFor(step) + SemanticCatalog.toggleDeclineTexts(step.id)
        if (dialogTexts.any { TextMatcher.normalizedContains(screenText, it) }) {
            recycleNode(root)
            AppLog.i(TAG, "toggle retry skipped: dialog on screen step=${step.id}")
            return ToggleEffect.NONE
        }
        val node = findSwitchByText(root, texts)
        if (node == null) {
            recycleNode(root)
            AppLog.i(TAG, "toggle retry skipped: row gone step=${step.id}")
            return ToggleEffect.NONE
        }
        val rect = Rect().also { node.getBoundsInScreen(it) }
        if (!hasTappableBounds(rect)) {
            recycleNode(node)
            recycleNode(root)
            AppLog.w(TAG, "toggle retry skipped: bounds degenerate step=${step.id}")
            return ToggleEffect.NONE
        }
        // Заблокированный ROM тумблер: штатный гейт [SWITCH_DISABLED_BY_ROM] стоит выше по
        // потоку, здесь — вторая линия. Повтор по неактивной строке не делается ни в форварде,
        // ни в откате: один повтор и честный провал, никакого цикла.
        val tapRow = clickableAncestorOrSelf(node)
        val enabled = node.isEnabled || (tapRow?.isEnabled ?: false)
        if (tapRow != null && tapRow !== node) recycleNode(tapRow)
        if (!enabled) {
            recycleNode(node)
            recycleNode(root)
            AppLog.w(TAG, "toggle retry skipped: switch disabled by rom step=${step.id}")
            return ToggleEffect.NONE
        }
        recycleNode(node)
        recycleNode(root)
        val tapped = withOverlayPassthrough { tapAtRaw(rect.centerX(), rect.centerY()) }
        AppLog.i(
            TAG,
            "toggle retry: coordinate tap step=${step.id} " +
                "center=(${rect.centerX()},${rect.centerY()}) ok=$tapped"
        )
        if (!tapped) return ToggleEffect.NONE
        return awaitToggleEffect(step, texts)
    }

    // ═════════════════════════════════════════════════════════════════════
    // П.4: Структурный поиск ⋮/⚙ (4 уровня)
    // ═════════════════════════════════════════════════════════════════════
    /**
     * Открывает уровень-меню (⋮/⚙/☰). Возвращает true, если тап отправлен;
     * [onTapped] получает центр нажатого узла — вызывающий повторяет тап координатой,
     * если MIUI проигнорировал ACTION_CLICK (шестерёнка Mi Браузера открывала настройки
     * только тапом по центру: ручная проверка (846,197) на устройстве).
     */
    private suspend fun findAndTapOverflow(
        texts: List<String> = OVERFLOW_TEXTS,
        onTapped: (Int, Int) -> Unit = { _, _ -> }
    ): Boolean {
        val root = service.rootInActiveWindow ?: return false

        suspend fun tap(node: AccessibilityNodeInfo): Boolean {
            val rect = Rect().also { node.getBoundsInScreen(it) }
            val tapped = tapNode(node)
            if (tapped) onTapped(rect.centerX(), rect.centerY())
            return tapped
        }

        // Шапка в приоритете: «Показать меню» (Музыка) важнее «Больше меню» у строки
        // списка, иначе тап уходит в контекстное меню трека и уровень не открывается.
        findHeaderMenu(root)?.let {
            val tapped = tap(it); recycleNode(it); recycleNode(root); return tapped
        }
        // Точное совпадение подписи уровня — до поиска по вхождению: шестерёнка Mi Браузера
        // описана ровно «Настройки», а поиск по вхождению цеплял первое похожее слово
        // (строка ленты/поисковая строка) и тап уходил в голосовой ввод вместо настроек
        // (прогон rmuehut5w: drill_failed в com.google.android.tts).
        findExactClickableByText(root, texts)?.let {
            val tapped = tap(it); recycleNode(it); recycleNode(root); return tapped
        }
        // Символьная иконка уровня-меню («⚙», «⋮», «☰») — точнее слова: на экране профиля
        // Mi Браузера «Настройки» встречается и в ленте, тап уходил не в меню настроек
        // (прогон rmuef7nbf: drill ушёл мимо настроек браузера).
        findClickableByText(root, texts.filter { isGlyphOnly(it) })?.let {
            val tapped = tap(it); recycleNode(it); recycleNode(root); return tapped
        }
        findClickableByText(root, texts)?.let {
            val tapped = tap(it); recycleNode(it); recycleNode(root); return tapped
        }
        findOverflowByContentDescription(root)?.let {
            val tapped = tap(it); recycleNode(it); recycleNode(root); return tapped
        }
        findOverflowByPosition(root)?.let {
            val tapped = tap(it); recycleNode(it); recycleNode(root); return tapped
        }
        recycleNode(root)
        return performOverflowGesture()
    }

    /** Кнопка меню в шапке: кликабельный узел с описанием вида «Показать меню». */
    private fun findHeaderMenu(root: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        NodeTree.findInTree(root) { node ->
            val id = node.viewIdResourceName.orEmpty()
            val desc = node.contentDescription?.toString().orEmpty()
            if (id.endsWith("item_menu")) return@findInTree false
            desc.isNotBlank() && HEADER_MENU_TEXTS.any { TextMatcher.normalizedContains(desc, it) } &&
                !isForbiddenTapTarget(node)
        }

    private fun findOverflowByContentDescription(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val result = mutableListOf<AccessibilityNodeInfo>()
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 20) return
            val desc = node.contentDescription?.toString() ?: ""
            if (desc.isNotBlank() && OVERFLOW_TEXTS.any { TextMatcher.normalizedContains(desc, it) } &&
                !isForbiddenTapTarget(node)
            ) {
                result.add(node); return
            }
            for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1)
        }
        walk(root, 0)
        return result.firstOrNull()
    }

    private fun findOverflowByPosition(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        // Диалог на экране: позиционный тап в правый верхний угол попадает по dim-фону
        // (у PrivacyGrantDialog Загрузок он clickable на весь экран) и ЗАКРЫВАЕТ диалог
        // отменой вместо согласия. Стену обязан принимать ConsentWallHandler, а не слепой
        // fallback (прогон rmvikvzqm: согласие не нажато, downloads упал по timeout).
        if (!positionalTapAllowed(root)) {
            AppLog.i(TAG, "overflow by position: alert dialog on screen — positional tap skipped")
            return null
        }
        val screen = displayBounds()
        val xMin = (screen.width() * 0.85f).toInt()
        val yMax = (screen.height() * 0.15f).toInt()
        val candidates = mutableListOf<AccessibilityNodeInfo>()

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 20) return
            if (node.isClickable) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                // Вырожденные bounds (MIUI: top>bottom) дают центр за пределами дисплея.
                if (rect.width() > 0 && rect.height() > 0 &&
                    rect.centerX() >= xMin && rect.centerY() <= yMax &&
                    !isForbiddenTapTarget(node)
                ) {
                    candidates.add(node)
                }
            }
            for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1)
        }
        walk(root, 0)
        return candidates.maxByOrNull {
            val r = Rect(); it.getBoundsInScreen(r); r.centerY() * 1000 - r.centerX()
        }
    }

    /**
     * Слепой тап по позиции в правом верхнем углу. [stayInPackage] — пакет экрана до тапа:
     * если тап открыл чужое приложение (Mi Браузер → голосовой ввод Google TTS, прогон
     * rmuef7nbf), уровень не продолжается на чужом экране — шаг честно уходит в drill_failed
     * вместо ложной работы в другом приложении.
     */
    private suspend fun performOverflowGesture(stayInPackage: String? = null): Boolean {
        // Слепой позиционный жест по открытому диалогу = отмена согласия: не жмём.
        val allowed = runCatching {
            val root = service.rootInActiveWindow
            try {
                positionalTapAllowed(root) &&
                    !(root != null && cornerHasForbiddenTarget(root))
            } finally {
                root?.let { recycleNode(it) }
            }
        }.getOrDefault(false)
        if (!allowed) {
            AppLog.i(TAG, "overflow gesture skipped (alert dialog or exit control in corner)")
            return false
        }
        val screen = displayBounds()
        for ((fx, fy) in OVERFLOW_GESTURE_POINTS) {
            if (cancelled) return false
            if (tapAt((screen.width() * fx).toInt(), (screen.height() * fy).toInt())) {
                delay(UI_SETTLE_DELAY_MS)
                if (stayInPackage != null) {
                    val now = activePackage()
                    if (now != null && !now.equals(stayInPackage, ignoreCase = true)) {
                        AppLog.w(TAG, "overflow gesture: экран сменился на '$now' — уровень прерван")
                        return false
                    }
                }
                return true
            }
        }
        return false
    }

    /** Тап с временно снятым поглощением тапов оверлеем (см. [withOverlayPassthrough]). */
    private suspend fun tapAt(x: Int, y: Int): Boolean = withOverlayPassthrough { tapAtRaw(x, y) }

    /**
     * Инъекция жеста при снятом поглощении тапов оверлеем.
     *
     * Оверлей Простого режима поглощает касания по всей площади (инвариант: пользователь
     * не прерывает автоматизацию), но это поглощение перехватывает и НАШИ жесты
     * ([AccessibilityService.dispatchGesture]): долгий тап по папке рабочего стола не
     * доходил до лаунчера («folder: editor not opened»), а тап в зоне кнопки «Отмена»
     * панели останавливал прогон целиком — `OverlaySvc: automation cancelled by user`,
     * прогон rmuh2vb1r умер на шаге 27/28 без действий владельца.
     *
     * На время жеста окно делаем не-перехватывающим (FLAG_NOT_TOUCHABLE) и сразу
     * возвращаем поглощение: вне моментов инъекции окно блокирует пользователя.
     */
    internal suspend fun withOverlayPassthrough(
        gestureMs: Long = OVERLAY_PASSTHROUGH_WINDOW_MS,
        block: suspend () -> Boolean
    ): Boolean {
        // Сторож ±500 мс вокруг инъекции (S4): пока жест идёт, оверлей игнорирует
        // нажатия своих кнопок — случайный тап по «Отменить оптимизацию» отменял прогон
        // целиком (прогон rmuh2vb1r, шаг 27/28). Сама отмена теперь ещё и подтверждается.
        OverlayController.armGestureGuard(gestureMs)
        // Пропуск касаний включается НЕ сменой флага окна, а временным окном в
        // touch-listener'е: на MIUI 13 смена FLAG_NOT_TOUCHABLE схлопывает
        // ACCESSIBILITY_OVERLAY в 0x0 и больше его не восстановить (прогон rmuih76mh).
        OverlayController.setPassthrough(service, OVERLAY_PASSTHROUGH_WINDOW_MS)
        // Запрос доезжает до сервиса асинхронно (`startService`): жест, отданный сразу,
        // попадает в ещё-перехватывающее окно и пропадает (прогон rmumuqr53:
        // `tap … via=node` → `touch intercepted x=972 y=2182`, окно открылось на 60 мс
        // позже, а ретрай ударил по соседнему узлу). Ждём подтверждение ПЕРЕД инъекцией.
        awaitPassthrough()
        return block()
    }

    /**
     * Ждёт подтверждения passthrough-окна (сервис зовёт [OverlayController.markPassthrough]).
     * Если оверлей не прикреплён (тесты, Про-режим), ждать нечего — инжектим сразу.
     */
    private suspend fun awaitPassthrough(timeoutMs: Long = OVERLAY_PASSTHROUGH_WAIT_MS) {
        if (!OverlayController.isAttached) return
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (OverlayController.isPassthroughActive()) return
            delay(OVERLAY_PASSTHROUGH_POLL_MS)
        }
        AppLog.w(TAG, "overlay passthrough not confirmed within ${timeoutMs}ms — injecting anyway")
    }

    private suspend fun tapAtRaw(x: Int, y: Int): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 50)).build()
        return suspendCancellableCoroutine { cont ->
            // Жест не отправлен — сразу false, иначе шаг висит до общего таймаута
            // (callback в этом случае никогда не вызывается).
            val dispatched =
                service.dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(g: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(g: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                }, null)
            if (!dispatched && cont.isActive) cont.resume(false)
            // Метрика: считаем только отправленную инъекцию (неудачная отправка не тап).
            if (dispatched) stepMetrics.recordTap()
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // Папки рабочего стола: «Рекомендуемое сегодня» внутри папки лаунчера
    // ════════════════════════════════════════════════════════════════════

    /**
     * Рекомендации в папках рабочего стола: открываем папку лаунчера, затем её
     * редактор (тап по названию, иначе долгий тап → «Изменить папку») и выключаем
     * «Рекомендуемое сегодня». Имя папки задаёт пользователь, поэтому папка
     * ищется структурно, а тумблер — по семантике каталога и гейту уверенности.
     */
    /**
     * Рекомендации в папках рабочего стола. Порядок работы:
     * 1) если владелец уже открыл папку или её редактор — работаем в текущем окне
     *    (resetToHome не делаем: помощь пользователя не выбрасываем);
     * 2) иначе идём на рабочий стол и проверяем ПАПКИ по очереди;
     * 3) «секции рекомендаций нет» в одной папке не завершает шаг — проверяем остальные,
     *    и только пройдя все, отдаём честное «настройки нет на устройстве».
     */
    internal suspend fun toggleHomeFolderSuggestions(step: SimpleSteps.Step): Result {
        val toggleTexts = SemanticCatalog.itemTexts(step.id)
        val editorMarkers = SemanticCatalog.screenMarkers(step.id)
        val menuTexts = SemanticCatalog.overflowMenuLabels(step.id)

        // Владелец мог открыть папку вручную: сначала пробуем его окно, а не рабочий стол.
        val openState = currentFolderState(toggleTexts)
        if (openState != FolderState.NONE) {
            AppLog.i(TAG, "folder: открытое окно лаунчера ($openState) — работаем в нём")
            StepDiagnostics.note(step.id, "FOLDER", "resume=" + openState)
            if (openState == FolderState.POPOVER) {
                currentFolderTitleLabel()?.let { label ->
                    if (tapFolderTitle(label)) delay(UI_SETTLE_DELAY_MS)
                }
            }
            toggleWithGate(step, toggleTexts, editorMarkers)?.let { result ->
                currentFolderTitleLabel()?.let { name -> rememberFolderName(step.id, name) }
                return result
            }
            AppLog.i(TAG, "folder: в открытом окне секции рекомендаций нет")
        }

        resetToHome()
        delay(UI_SETTLE_DELAY_MS)

        // Подсказки имён: сначала запомненное на этом устройстве, затем каталог (слова
        // локали + имя страны региона). Полного перебора папок нет: у владельца бывает
        // 20 папок, поэтому сначала идут только «похожие на нужную».
        val hints = (
            listOfNotNull(loadFolderHints()[folderHintKey(step.id)]) +
                SemanticCatalog.folderNameHints(step.id, runCatching { romProfile.regionCode }.getOrNull())
            ).distinct()
        val candidates = collectFolderCandidatesAcrossPages(hints, MAX_FOLDER_PROBES)
            .sortedByDescending { node -> if (matchesFolderHint(folderLabel(node), hints)) 1 else 0 }
        val hintMatch = candidates.any { matchesFolderHint(folderLabel(it), hints) }
        val probeLimit = if (hints.isEmpty() || hintMatch) MAX_FOLDER_PROBES else MAX_FOLDER_STRUCTURAL_PROBES
        StepDiagnostics.note(
            step.id, "FOLDER",
            "candidates=" + candidates.size + " hints=" + hints.size +
                " hintMatch=" + hintMatch + " limit=" + probeLimit
        )
        AppLog.i(
            TAG,
            "folder: candidates=" + candidates.size + " hints=" + hints.size +
                " hintMatch=" + hintMatch + " step=" + step.id
        )
        if (candidates.isEmpty()) return Result(false, "folder_not_found")

        var probed = 0
        var foldersChecked = 0
        // Кандидаты без СИЛЬНОГО подтверждения редактора и сорвавшиеся тапы: по ним
        // «секции нет» не выносится, а открытый пункт «пересбор кандидатов» становится
        // измеримым (taps_failed > 0 — узлы устарели). Промахи разделены по сигналу:
        // weak — редактор подтверждён слабо, none — редактор не открылся вовсе.
        var strongConfirmed = 0
        var weakConfirmed = 0
        var noneOrMissed = 0
        var tapsFailed = 0
        for (candidate in candidates) {
            if (probed >= probeLimit) break
            if (remainingBudgetMs() < FOLDER_BUDGET_RESERVE_MS) {
                AppLog.w(TAG, "folder: бюджет шага на исходе, папки не проверяем дальше")
                break
            }
            probed++
            if (cancelled) return Result(false, REASON_CANCELLED)
            if (!awaitOverlayReadyOrPause()) return Result(false, "overlay_lost")

            val label = folderLabel(candidate)
            val rect = Rect()
            candidate.getBoundsInScreen(rect)
            StepDiagnostics.note(
                step.id, "FOLDER",
                "probe=" + probed + " name=" + label +
                    " hint=" + matchesFolderHint(label, hints) + " class=" + candidate.className
            )
            val tapped = tapNode(candidate)
            recycleNode(candidate)
            if (!tapped) {
                AppLog.w(TAG, "folder: tap failed for " + label)
                tapsFailed++
                continue
            }
            delay(FOLDER_OPEN_DELAY_MS)

            // Иконка приложения внешне похожа на папку: признак папки — лаунчер остался
            // в фокусе (тап по приложению сменил бы пакет).
            val foreground = activePackage()
            if (foreground != null && !isLauncherPackage(foreground)) {
                StepDiagnostics.note(
                    step.id, "FOLDER",
                    "probe=" + probed + " name=" + label + " not_a_folder fg=" + foreground
                )
                AppLog.i(TAG, "folder: " + label + " не папка (fg=" + foreground + ")")
                resetToHome()
                delay(UI_SETTLE_DELAY_MS)
                continue
            }
            AppLog.i(TAG, "folder: popover opened for " + label)
            foldersChecked++

            val evidence = openFolderEditor(
                folderLabel = label,
                folderX = rect.centerX().toFloat(),
                folderY = rect.centerY().toFloat(),
                menuTexts = menuTexts,
                editorMarkers = editorMarkers,
                toggleTexts = toggleTexts
            )
            if (evidence == FolderEditorEvidence.NONE) {
                // У ЭТОЙ папки секция/редактор не открылись: первая по дереву папка
                // может быть не той (владелец: робот открывает не те папки) — проверяем
                // следующую, а не объявляем шаг неприменимым.
                AppLog.w(TAG, "folder: editor not opened for " + label + " — следующая папка")
                StepDiagnostics.note(
                    step.id, "FOLDER", "editor_not_opened name=" + label + " evidence=none"
                )
                noneOrMissed++
                leaveFolderEditor()
                continue
            }
            val result = toggleWithGate(step, toggleTexts, editorMarkers)
            leaveFolderEditor()
            if (result != null) {
                // Секция рекомендаций подтвердила папку: запоминаем имя, чтобы больше не
                // перебирать папки и не зависеть от переименований на прошивке.
                rememberFolderName(step.id, label)
                return result
            }
            if (evidence == FolderEditorEvidence.WEAK) {
                // Редактор подтверждён СЛАБО (маркеры каталога без заголовка поповера): это мог
                // быть список приложений рабочего стола — «секции нет» отсюда не выводится,
                // кандидат считается промахом (прогон rmvb6atul: вывод об отсутствии настройки
                // был сделан на экране списка приложений).
                AppLog.w(
                    TAG,
                    "folder: редактор подтверждён слабо для " + label + " — следующая папка"
                )
                StepDiagnostics.note(
                    step.id, "FOLDER", "editor_not_opened name=" + label + " evidence=weak"
                )
                weakConfirmed++
                continue
            }
            AppLog.i(TAG, "folder: в папке " + label + " секции рекомендаций нет — следующая")
            strongConfirmed++
            StepDiagnostics.note(
                step.id, "FOLDER", "no_suggestions name=" + label + " evidence=strong"
            )
        }

        val walkReason = folderWalkReason(
            foldersChecked = foldersChecked,
            strongConfirmed = strongConfirmed,
            reverse = reverseCtx != null
        )
        if (walkReason == FOLDER_EDITOR_NOT_OPENED) {
            // Папки есть, но ни одну не довели до секции с сильным подтверждением: честный
            // промах автоматизации (ведро «не нашёл» в отчёте), а не «нет на устройстве».
            StepDiagnostics.note(
                step.id,
                "APPLICABILITY",
                "folder_editor_not_opened folders=" + foldersChecked +
                    " strong=" + strongConfirmed + " weak=" + weakConfirmed +
                    " none=" + noneOrMissed +
                    " taps_failed=" + tapsFailed + " reverse=" + (reverseCtx != null)
            )
            return Result(false, FOLDER_EDITOR_NOT_OPENED)
        }
        // Сильное подтверждение было, а строки-цели в папках нет: в форварде это состояние
        // устройства (секция выключена вместе с msa/персонализацией), в ОТКАТЕ — исчезнувшая
        // строка, которую мы сами и тумбили (прогон rmvb6atul: папка «Russia» тумблернулась
        // в прямой фазе того же прогона).
        AppLog.i(
            TAG,
            "folder: секции рекомендаций нет — " + walkReason + " (" + foldersChecked + " папок)"
        )
        StepDiagnostics.note(
            step.id,
            "APPLICABILITY",
            walkReason + " folders=" + foldersChecked +
                " strong=" + strongConfirmed + " weak=" + weakConfirmed +
                " none=" + noneOrMissed +
                " taps_failed=" + tapsFailed + " reverse=" + (reverseCtx != null)
        )
        return Result(false, walkReason)
    }

    /**
     * Кандидаты-иконки рабочего стола: подпись + структура иконки лаунчера
     * (`icon_container`/`icon_title`) либо класс/описание папки. Папка внешне не
     * отличима от приложения, поэтому кандидаты упорядочены «похожие на папку» →
     * остальные, а фактический признак проверяется в рутине (фокус остался лаунчером).
     */
    internal fun homeFolderCandidates(): List<AccessibilityNodeInfo> =
        // Только папки: иконка приложения секции рекомендаций не содержит, а пробы по
        // ним жгли бюджет шага (прогон rmua2sd7x: probes 1-6 = Проводник, Заметки…).
        scanHomeRoot { isFolderCandidate(it) }

    /**
     * Кандидаты-папки СО СТРАНИЦ рабочего стола: текущая, затем до [HOME_PAGE_SWEEP_MAX]
     * страниц вперёд (папка с рекомендациями у владельца стояла не на первой), после —
     * возврат на исходную страницу. Листаем только пока папка «по подсказке» не найдена
     * и кандидатов меньше лимита: полный перебор страниц жёг бюджет шага (C4/R2-5).
     */
    private suspend fun collectFolderCandidatesAcrossPages(
        hints: List<String>,
        limit: Int
    ): List<AccessibilityNodeInfo> {
        val seen = LinkedHashMap<String, AccessibilityNodeInfo>()
        fun collect() {
            for (node in homeFolderCandidates()) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val key = folderLabel(node) + "#" + rect.toShortString()
                if (seen.containsKey(key)) recycleNode(node) else seen[key] = node
            }
        }
        collect()
        var pages = 0
        while (pages < HOME_PAGE_SWEEP_MAX && seen.size < limit && !cancelled &&
            !seen.values.any { matchesFolderHint(folderLabel(it), hints) }
        ) {
            if (!swipeHomePage(forward = true)) break
            pages++
            collect()
        }
        repeat(pages) { if (!cancelled) swipeHomePage(forward = false) }
        if (pages > 0) AppLog.i(TAG, "folder: pages swept=" + pages + " candidates=" + seen.size)
        return seen.values.toList()
    }

    /** Горизонтальный свайп страницы рабочего стола (лаунчер остаётся в фокусе). */
    private suspend fun swipeHomePage(forward: Boolean): Boolean {
        val screen = displayBounds()
        val y = screen.height() * 0.55f
        val from = if (forward) screen.width() * 0.85f else screen.width() * 0.15f
        val to = if (forward) screen.width() * 0.15f else screen.width() * 0.85f
        val ok = performGesture(from, y, to, y, HOME_PAGE_SWIPE_MS)
        delay(HOME_PAGE_SWIPE_SETTLE_MS)
        return ok
    }

    /** Иконка рабочего стола: кликабельный узел с подписью и структурой иконки. */
    internal fun isHomeIconNode(node: AccessibilityNodeInfo): Boolean {
        if (!node.isClickable || folderLabel(node).isBlank()) return false
        if (isFolderCandidate(node)) return true
        return NodeTree.findInTree(node) { child ->
            val id = child.viewIdResourceName ?: ""
            id.endsWith("icon_container") || id.endsWith("icon_title")
        } != null
    }

    /** Пакет в фокусе: отличает поповер папки от запущенного приложения. */
    private fun activePackage(): String? {
        val root = service.rootInActiveWindow ?: return null
        val pkg = root.packageName?.toString()
        recycleNode(root)
        return pkg
    }

    private fun isLauncherPackage(pkg: String): Boolean =
        LAUNCHER_PACKAGES.any { it.equals(pkg, ignoreCase = true) }

    /**
     * Пакет входа нейтрален для шага: Настройки, лаунчер и системные поверхности. Вход в них
     * не подтверждает экран шага — повтор такой попытки ничего не меняет (цикл входа отката).
     */
    private fun isNeutralEntryPackage(pkg: String): Boolean =
        pkg.equals(SETTINGS_PACKAGE, ignoreCase = true) ||
            isLauncherPackage(pkg) ||
            SYSTEM_SURFACE_PACKAGES.any { it.equals(pkg, ignoreCase = true) }

    private fun scanHomeRoot(
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): List<AccessibilityNodeInfo> {
        val root = service.rootInActiveWindow ?: return emptyList()
        val found = NodeTree.findAllInTree(root, predicate)
        recycleNode(root)
        return found
    }

    /** Папка лаунчера: класс/описание содержат folder, у узла есть подпись. */
    internal fun isFolderCandidate(node: AccessibilityNodeInfo): Boolean {
        if (folderLabel(node).isBlank()) return false
        if (isFolderGridCandidate(node)) return true
        val cls = node.className?.toString()?.lowercase(Locale.ROOT).orEmpty()
        if (cls.contains("folder")) return true
        val desc = node.contentDescription?.toString()?.lowercase(Locale.ROOT).orEmpty()
        return desc.contains("folder") || desc.contains("папка")
    }

    /**
     * Превью папки лаунчера POCO/MIUI: контейнер `preview_icons_container` либо
     * несколько элементов `itemN` внутри иконки. У иконки приложения превью-сетки нет
     * (`icon_icon` + `cover`), поэтому признак различает их без класса/описания.
     *
     * Дамп рабочего стола POCO Launcher: папка с рекомендациями — обычный
     * кликабельный `FrameLayout desc='Russia'` без слова «folder» в классе и описании,
     * из-за чего она не попадала в первые пробы (`homeFolderCandidates` сортирует
     * «похожие на папку» вперёд) и шаг `folder_recommendations` тратил лимит
     * `MAX_FOLDER_PROBES` на обычные иконки (прогон rmua2sd7x: probes 1–6 = Проводник,
     * Заметки, Календарь, ShareMe, Погода, Безопасность; папка так и не проверена).
     */
    internal fun isFolderGridCandidate(node: AccessibilityNodeInfo): Boolean {
        if (!node.isClickable) return false
        if (NodeTree.findInTree(node) { child ->
                child.viewIdResourceName?.endsWith("preview_icons_container") == true
            } != null
        ) {
            return true
        }
        var items = 0
        var icons = 0
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > FOLDER_PREVIEW_DEPTH) return
            val id = n.viewIdResourceName?.substringAfterLast('/').orEmpty()
            if (id.startsWith("item")) items++
            val cls = n.className?.toString()?.lowercase(Locale.ROOT).orEmpty()
            if (cls.contains("imageview") && !n.contentDescription.isNullOrBlank()) icons++
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(node, 0)
        return items >= 2 || icons >= 2
    }

    /** Подпись папки: текст узла, иначе описание (имя задаёт пользователь). */
    private fun folderLabel(node: AccessibilityNodeInfo): String =
        node.text?.toString()?.trim().orEmpty().ifEmpty {
            node.contentDescription?.toString()?.trim().orEmpty()
        }

    /**
     * Открытие редактора папки: тап по названию в поповере, иначе долгий тап по
     * иконке папки и «Изменить папку» (HyperOS 2/3).
     */
    private suspend fun openFolderEditor(
        folderLabel: String,
        folderX: Float,
        folderY: Float,
        menuTexts: List<String>,
        editorMarkers: List<String>,
        toggleTexts: List<String>
    ): FolderEditorEvidence {
        // Лучшее свидетельство серии: STRONG возвращается сразу, WEAK запоминается и не мешает
        // следующей попытке тапа дать сильное подтверждение.
        var best = FolderEditorEvidence.NONE
        // Ждём поповер: без ожидания тап заголовка уходил в иконку рабочего стола ПОЗАДИ
        // поповера (анимация MIUI), редактор не открывался и шаг шёл искать другие папки
        // (прогон rmulg783z).
        if (awaitFolderPopover(FOLDER_POPOVER_WAIT_MS)) {
            repeat(FOLDER_TITLE_TAPS) { attempt ->
                if (cancelled) return FolderEditorEvidence.NONE
                if (!tapFolderTitle(folderLabel)) return@repeat
                delay(UI_SETTLE_DELAY_MS)
                val evidence = folderEditorEvidence(editorMarkers, toggleTexts)
                if (evidence == FolderEditorEvidence.STRONG) return evidence
                if (evidence == FolderEditorEvidence.WEAK) best = maxOf(best, evidence)
                AppLog.w(
                    TAG,
                    "folder: заголовок нажат, редактор не подтверждён " +
                        "(попытка " + (attempt + 1) + ", evidence=" + evidence + ")"
                )
            }
        } else {
            AppLog.w(TAG, "folder: поповер папки не появился за " + FOLDER_POPOVER_WAIT_MS + "ms")
        }
        if (menuTexts.isEmpty()) return best
        if (!awaitOverlayReadyOrPause()) return best
        // Контекстное меню папки живёт только на рабочем столе: возвращаемся.
        resetToHome()
        delay(UI_SETTLE_DELAY_MS)
        longPressAt(folderX, folderY)
        delay(FOLDER_OPEN_DELAY_MS)
        val root = service.rootInActiveWindow ?: return best
        val item = findClickableByText(root, menuTexts)
        if (item == null) {
            recycleNode(root)
            return best
        }
        val tapped = tapNode(item)
        recycleNode(item); recycleNode(root)
        delay(FOLDER_OPEN_DELAY_MS)
        if (!tapped) return best
        // Меню/long-press — второй путь к редактору (HyperOS 2/3): его свидетельство сильнее
        // слабого из серии тапов, поэтому берём максимум.
        return maxOf(best, folderEditorEvidence(editorMarkers, toggleTexts))
    }

    /**
     * Название папки ВНУТРИ поповера. Сначала — узел `id=title` (настоящий заголовок
     * открытой папки), и только потом мягкий поиск по подписи с исключением иконок
     * рабочего стола: они лежат в том же дереве позади поповера и несут ту же подпись
     * (`icon_title`), поэтому прежний код тапал именно иконку — редактор не открывался,
     * и шаг уходил искать другие папки (прогон rmulg783z).
     */
    private suspend fun tapFolderTitle(label: String): Boolean {
        findFolderTitleNode()?.let { node ->
            val tapped = tapNode(node)
            recycleNode(node)
            if (tapped) return true
        }
        val root = service.rootInActiveWindow ?: return false
        val candidates = NodeTree.findAllInTree(root, predicate = { node ->
            !node.text.isNullOrBlank() &&
                clickableAncestorOrSelf(node) != null &&
                !belongsToDesktopIcon(node)
        })
        recycleNode(root)
        val named = if (label.isNotBlank()) {
            candidates.firstOrNull { TextMatcher.normalizedContains(it.text?.toString(), label) }
        } else {
            null
        }
        val chosen = named ?: candidates.minByOrNull { node ->
            val rect = Rect()
            node.getBoundsInScreen(rect)
            rect.centerY()
        }
        candidates.forEach { if (it !== chosen) recycleNode(it) }
        chosen ?: return false
        val title = clickableAncestorOrSelf(chosen) ?: chosen
        val tapped = tapNode(title)
        recycleNode(chosen)
        if (title !== chosen) recycleNode(title)
        return tapped
    }

    /**
     * Имя папки совпало с подсказкой (каталог или обучение): сравнение мягкое, по локали.
     * Имя — только подсказка для порядка проверки: истина — наличие секции рекомендаций
     * внутри папки, поэтому переименование на прошивке не ломает поиск.
     */
    internal fun matchesFolderHint(label: String, hints: List<String>): Boolean {
        if (label.isBlank() || hints.isEmpty()) return false
        return hints.any { TextMatcher.normalizedContains(label, it) }
    }

    /**
     * Ключ обучения: шаг + регион + локаль. Имя папки задаёт прошивка региона, поэтому
     * после смены региона/локали запомненное имя не применяется (и перезапишется новым).
     */
    private fun folderHintKey(stepId: String): String {
        val region = runCatching { romProfile.regionCode }.getOrDefault("")
        return stepId + "|" + region + "|" + Locale.getDefault().language
    }

    /** Запомненные имена папок: читаются из DataStore один раз за прогон. */
    private var folderHintsCache: MutableMap<String, String>? = null

    private suspend fun loadFolderHints(): Map<String, String> {
        folderHintsCache?.let { return it }
        val store = prefs ?: return emptyMap()
        val json = runCatching { store.getFolderNameHints() }.getOrNull().orEmpty()
        if (json.isBlank()) return emptyMap()
        val cache = LinkedHashMap<String, String>()
        runCatching {
            val obj = org.json.JSONObject(json)
            obj.keys().forEach { key ->
                obj.optString(key).takeIf { it.isNotBlank() }?.let { cache[key] = it }
            }
        }.onFailure { AppLog.w(TAG, "folder hints parse failed: " + it.message) }
        folderHintsCache = cache
        return cache
    }

    /** Запоминает папку, в которой реально подтверждена секция рекомендаций. */
    private suspend fun rememberFolderName(stepId: String, label: String) {
        if (label.isBlank()) return
        val store = prefs ?: return
        val key = folderHintKey(stepId)
        val cache = folderHintsCache ?: loadFolderHints().toMutableMap().also { folderHintsCache = it }
        if (cache[key] == label) return
        cache[key] = label
        val json = cache.entries.joinToString(prefix = "{", postfix = "}") { (k, v) ->
            org.json.JSONObject.quote(k) + ":" + org.json.JSONObject.quote(v)
        }
        runCatching { store.saveFolderNameHints(json) }
            .onFailure { AppLog.w(TAG, "rememberFolderName failed: " + it.message) }
        StepDiagnostics.note(stepId, "FOLDER", "learned name=" + label)
    }

    /** Что сейчас открыто поверх рабочего стола: поповер папки, её редактор или ничего. */
    private enum class FolderState { NONE, POPOVER, EDITOR }

    /**
     * Состояние лаунчера: EDITOR — виден тумблер рекомендаций или поле переименования,
     * POPOVER — открыт поповер папки (есть её название `id=title`), NONE — рабочий стол
     * или чужое приложение. Нужно, чтобы не выбрасывать владельца с открытой папки на
     * рабочий стол (resetToHome) и работать в его окне.
     */
    private fun currentFolderState(toggleTexts: List<String>): FolderState {
        val root = service.rootInActiveWindow ?: return FolderState.NONE
        val pkg = root.packageName?.toString()
        if (pkg == null || !isLauncherPackage(pkg)) {
            recycleNode(root)
            return FolderState.NONE
        }
        val row = findSwitchByText(root, toggleTexts)
        val editor = NodeTree.findInTree(root) { n ->
            n.viewIdResourceName?.endsWith("rename_edit") == true
        }
        val title = NodeTree.findInTree(root) { n -> isFolderTitleNode(n) }
        recycleNode(row); recycleNode(editor); recycleNode(title)
        recycleNode(root)
        return when {
            row != null || editor != null -> FolderState.EDITOR
            title != null -> FolderState.POPOVER
            else -> FolderState.NONE
        }
    }

    /** Название папки в открытом поповере (узел `id=title` лаунчера). */
    private fun currentFolderTitleLabel(): String? {
        val root = service.rootInActiveWindow ?: return null
        val node = NodeTree.findInTree(root) { n -> isFolderTitleNode(n) }
        val label = node?.text?.toString()?.trim()
        recycleNode(node)
        recycleNode(root)
        return label?.takeIf { it.isNotEmpty() }
    }

    /**
     * Сила подтверждения редактора папки. Порядок объявления — ПО СИЛЕ (`NONE < WEAK < STRONG`),
     * поэтому `maxOf` даёт сильнейшее свидетельство серии тапов.
     */
    internal enum class FolderEditorEvidence { NONE, WEAK, STRONG }

    /**
     * Экран редактора папки и СИЛА подтверждения. Признаки: поле переименования `rename_edit`,
     * найденный тумблер рекомендаций (`STRONG`) либо маркеры каталога при исчезнувшем заголовке
     * поповера (`WEAK`). Маркеры сами по себе принимались только без заголовка (фоновые тексты
     * рабочего стола давали ложное «редактор открыт», прогон rmulg783z), но и в этом виде
     * признак слабый: на экране списка приложений `rename_edit` и тумблера нет, заголовка нет,
     * а маркеры совпадают — шаг объявлял «секции рекомендаций нет» по слабому свидетельству
     * (прогон rmvb6atul). Вердикт «секции нет» выносится только по [FolderEditorEvidence.STRONG].
     */
    internal fun folderEditorEvidence(
        markers: List<String>,
        toggleTexts: List<String>
    ): FolderEditorEvidence {
        val root = service.rootInActiveWindow ?: return FolderEditorEvidence.NONE
        val text = collectAllText(root)
        val renamed = NodeTree.findInTree(root) { node ->
            node.viewIdResourceName?.endsWith("rename_edit") == true
        }
        val byRename = renamed != null
        recycleNode(renamed)
        val switchNode = findSwitchByText(root, toggleTexts)
        val bySwitch = switchNode != null
        recycleNode(switchNode)
        val titleNode = NodeTree.findInTree(root) { node -> isFolderTitleNode(node) }
        val titleGone = titleNode == null
        recycleNode(titleNode)
        recycleNode(root)
        val byMarkers = markers.isNotEmpty() && markers.any { TextMatcher.normalizedContains(text, it) }
        return when {
            byRename || bySwitch -> FolderEditorEvidence.STRONG
            byMarkers && titleGone -> FolderEditorEvidence.WEAK
            else -> FolderEditorEvidence.NONE
        }
    }

    /** Заголовок открытого поповера: узел `id=title` с непустым текстом. Иконки рабочего
     *  стола позади поповера такого id не имеют (`icon_title`), поэтому признак отличает
     *  настоящий заголовок папки от её иконки. */
    internal fun findFolderTitleNode(): AccessibilityNodeInfo? {
        val root = service.rootInActiveWindow ?: return null
        val node = NodeTree.findInTree(root) { n -> isFolderTitleNode(n) }
        recycleNode(root)
        return node
    }

    /**
     * Заголовок папки лаунчера: ресурс ИМЕННО лаунчера `...:id/title` с непустым текстом.
     * Проверка только по суффиксу id находила ЧУЖИЕ заголовки: на рабочем столе есть виджеты
     * приложений с тем же суффиксом (`com.android.chrome:id/title` — виджет поиска), и тап
     * уходил в виджет вместо редактора папки (прогон rmulgzmdg).
     */
    internal fun isFolderTitleNode(node: AccessibilityNodeInfo): Boolean {
        if (!node.viewIdResourceName.orEmpty().endsWith("/title")) return false
        if (node.text.isNullOrBlank()) return false
        val pkg = node.packageName?.toString() ?: return false
        return isLauncherPackage(pkg)
    }

    /** Ждёт появления поповера папки: признак — заголовок `id=title`. */
    private suspend fun awaitFolderPopover(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cancelled) return false
            val title = findFolderTitleNode()
            if (title != null) {
                recycleNode(title)
                return true
            }
            delay(FOLDER_POPOVER_POLL_MS)
        }
        return false
    }

    /** Узел принадлежит иконке рабочего стола (позади поповера), а не самому поповеру. */
    internal fun belongsToDesktopIcon(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < ICON_ANCESTOR_DEPTH) {
            val id = cur.viewIdResourceName?.substringAfterLast("/").orEmpty()
            if (id == "icon_container" || id == "icon_title_container") return true
            cur = cur.parent
            depth++
        }
        return false
    }

    /**
     * Тумблер на целевом экране (редактор папки, настройки установщика): гейт
     * уверенности (keywords + маркеры + тумблер), checked_before в снапшот отката,
     * валидация после тапа. `null` — тумблера нет (пробуем следующую цель), иначе
     * результат шага.
     */
    private suspend fun toggleWithGate(
        step: SimpleSteps.Step,
        toggleTexts: List<String>,
        editorMarkers: List<String>
    ): Result? {
        val root = service.rootInActiveWindow ?: return null
        val screenText = collectAllText(root)
        val switchNode = findSwitchByText(root, toggleTexts)
        val decision = SemanticGate.decide(
            keywords = toggleTexts,
            screenText = screenText,
            screenMarkers = editorMarkers,
            switchFound = switchNode != null,
            hasTapFallback = false
        )
        SemanticGate.log(step.id, decision)
        if (switchNode == null) {
            recycleNode(root)
            return null
        }
        if (!decision.act) {
            AppLog.w(TAG, "folder: low confidence in editor (${decision.detail}) — не тумблим")
            recycleNode(switchNode); recycleNode(root)
            return null
        }
        val checkedBefore = SwitchFinder.isChecked(switchNode)
        recordCheckedBefore(step.id, checkedBefore)
        if (checkedBefore == step.targetChecked) {
            AppLog.i(TAG, "folder: '${toggleTexts.firstOrNull()}' already off — nothing to toggle")
            recycleNode(switchNode); recycleNode(root)
            return Result(true, "already_off")
        }
        val tapped = tapNode(switchNode)
        recycleNode(switchNode); recycleNode(root)
        if (!tapped) return Result(false, "tap_failed")
        // Ранний выход по факту состояния вместо фиксированных 600 мс.
        waitFor(
            stepId = step.id,
            reason = WAIT_VERIFY_STATE,
            timeoutMs = CONFIRM_RETRY_MS,
            pollMs = WAIT_POLL_FAST_MS
        ) { switchReachedTarget(step, toggleTexts) }
        if (!verifySwitchState(step, toggleTexts)) {
            AppLog.w(TAG, "folder: switch state not verified after tap (step=${step.id})")
            return Result(false, "verify_failed")
        }
        AppLog.i(TAG, "folder: toggled '${toggleTexts.firstOrNull()}' step=${step.id}")
        return Result(true, "toggled")
    }

    /** Закрываем редактор папки (Back ×2) и возвращаемся на рабочий стол. */
    private suspend fun leaveFolderEditor() {
        repeat(2) {
            if (cancelled) return
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            delay(UI_SETTLE_DELAY_MS)
        }
        resetToHome()
        delay(UI_SETTLE_DELAY_MS)
    }

    /** Долгий тап по координатам (контекстное меню папки на HyperOS 2/3). */
    private suspend fun longPressAt(x: Float, y: Float): Boolean =
        performGesture(x, y, x, y, LONG_PRESS_MS)

    // ════════════════════════════════════════════════════════════════════
    // Установщик приложений: настройки проверки (APK не устанавливаем)
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Проверка приложений при установке: открываем активность настроек установщика
     * (та же, что даёт шестерёнка в окне проверки) и выключаем «Получать
     * рекомендации». Установка APK не запускается: ни один текст-подтверждение
     * установки не тапается (guard [isInstallConfirmText]), после шага — HOME.
     */
    internal suspend fun toggleInstallerRecommendations(step: SimpleSteps.Step): Result {
        val toggleTexts = SemanticCatalog.itemTexts(step.id)
        val settingsMarkers = SemanticCatalog.screenMarkers(step.id)
        // Страховка: подписи тумблера из каталога не должны выглядеть как «Установить».
        if (toggleTexts.any { isInstallConfirmText(it) }) {
            AppLog.w(TAG, "installer: catalog label looks like an install confirmation — step skipped")
            return Result(false, "catalog_label_looks_like_install")
        }
        val candidates = installerSettingsCandidates(candidatePackages(step))
        StepDiagnostics.note(step.id, "INSTALLER", "candidates=${candidates.size}")
        AppLog.i(TAG, "installer: candidates=${candidates.size} step=${step.id}")
        // Активности установщика (`.SettingsActivity`, `.activity.ScanActivity`) не exported:
        // запуск из стороннего актора → Permission Denial, фильтры помечены
        // category.MONKEY (пробы 2026-09-26). Экран настроек («Расширенные настройки» →
        // «Получать рекомендации») живёт только внутри потока установки, который открывает
        // MIUI. Поэтому сначала проверяем, не открыт ли он УЖЕ (установка из магазина/
        // браузера) — и работаем на нём, ничего не запуская и ничего не устанавливая.
        if (isInstallerSettingsScreen(settingsMarkers, toggleTexts)) {
            AppLog.i(TAG, "installer: settings screen already open — toggling in place")
            StepDiagnostics.note(step.id, "INSTALLER", "screen_already_open")
            val live = toggleWithGate(step, toggleTexts, settingsMarkers)
            pressBackToNeutral()
            return live ?: Result(false, NOT_APPLICABLE)
        }
        if (candidates.isEmpty()) {
            // S15: у установщика нет экспортированных активностей настроек — это
            // неприменимость на прошивке, а не провал автоматизации (ручная памятка
            // package_installer остаётся в отчёте).
            StepDiagnostics.note(step.id, "APPLICABILITY", "installer_settings_not_found")
            AppLog.i(TAG, "installer: no settings activities — installer_settings_not_found")
            return Result(false, INSTALLER_SETTINGS_ABSENT)
        }

        var tried = 0
        var launchedAny = false
        for (component in candidates) {
            if (tried >= MAX_INSTALLER_CANDIDATES) break
            tried++
            if (cancelled) return Result(false, REASON_CANCELLED)
            if (!awaitOverlayReadyOrPause()) return Result(false, "overlay_lost")
            val short = component.flattenToShortString()
            StepDiagnostics.note(step.id, "INSTALLER", "open=$tried component=$short")
            if (!launchComponent(component)) {
                AppLog.w(TAG, "installer: launch failed for $short")
                continue
            }
            launchedAny = true
            // Экран настроек установщика поднимается не мгновенно: опрос вместо паузы,
            // как только он на месте — идём дальше.
            waitFor(
                stepId = step.id,
                reason = WAIT_APP_ENTRY,
                timeoutMs = APP_LAUNCH_DELAY_MS,
                pollMs = WAIT_POLL_FAST_MS
            ) { isInstallerSettingsScreen(settingsMarkers, toggleTexts) }
            handleConsentWalls(step)
            if (!isInstallerSettingsScreen(settingsMarkers, toggleTexts)) {
                AppLog.w(TAG, "installer: not a settings screen ($short)")
                pressBackToNeutral()
                continue
            }
            val result = toggleWithGate(step, toggleTexts, settingsMarkers)
            pressBackToNeutral()
            if (result != null) return result
            AppLog.i(TAG, "installer: no switch on $short — next activity")
        }
        if (!launchedAny) {
            // S15: все кандидаты отказали в старте (Permission Denial / SecurityException) —
            // честная неприменимость вместо switch_not_found.
            StepDiagnostics.note(step.id, "APPLICABILITY", "installer_settings_denied tried=$tried")
            AppLog.i(TAG, "installer: all candidates denied launch — installer_settings_denied")
            return Result(false, INSTALLER_SETTINGS_DENIED)
        }
        return Result(false, "switch_not_found")
    }

    /**
     * Кандидаты-активности настроек установщика: экспортируемые активности с
     * признаком настроек/проверки. Полный список пишется в StepDiag — по нему
     * debug-прогон показывает фактическую активность на конкретной прошивке.
     */
    internal fun installerSettingsCandidates(packages: List<String>): List<ComponentName> {
        val pm = runCatching { service.packageManager }.getOrNull() ?: return emptyList()
        val result = ArrayList<ComponentName>()
        for (pkg in packages) {
            val info = runCatching {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(pkg, PackageManager.GET_ACTIVITIES)
            }.getOrNull() ?: continue
            val activities = info.activities.orEmpty()
            StepDiagnostics.note(
                "installer", "ACTIVITIES",
                "pkg=$pkg exported=" + activities.filter { it.exported }.joinToString(",") { it.name }
            )
            activities.filter { it.exported && isInstallerSettingsActivity(it.name) }
                .forEach { result.add(ComponentName(pkg, it.name)) }
        }
        return result
    }

    /**
     * Признак активности настроек: settings/preference/recommend/advanced/scan.
     * Активности самой установки (`PackageInstallerActivity`, `InstallAppProgress`)
     * сюда не попадают — установку мы не открываем.
     */
    internal fun isInstallerSettingsActivity(name: String): Boolean {
        val n = name.lowercase(Locale.ROOT)
        return INSTALLER_SETTINGS_KEYWORDS.any { n.contains(it) }
    }

    /** Тексты подтверждения установки: по ним не тапаем никогда. */
    internal fun isInstallConfirmText(text: String): Boolean {
        val n = TextMatcher.normalize(text)
        return n.isNotEmpty() && INSTALL_CONFIRM_TEXTS.any { n.contains(it) }
    }

    private fun launchComponent(component: ComponentName): Boolean = try {
        service.startActivity(
            Intent(Intent.ACTION_MAIN)
                .setComponent(component)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        true
    } catch (e: Exception) {
        AppLog.w(TAG, "installer: startActivity failed: ${e.message}")
        false
    }

    /** Экран настроек установщика: маркеры каталога или найденный тумблер. */
    private fun isInstallerSettingsScreen(markers: List<String>, toggleTexts: List<String>): Boolean {
        val root = service.rootInActiveWindow ?: return false
        val text = collectAllText(root)
        val hasSwitch = findSwitchByText(root, toggleTexts) != null
        recycleNode(root)
        val markerHit = markers.isNotEmpty() && markers.any { TextMatcher.normalizedContains(text, it) }
        return markerHit || hasSwitch
    }

    /** Закрываем экран установщика и возвращаемся на рабочий стол. */
    private suspend fun pressBackToNeutral() {
        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        delay(UI_SETTLE_DELAY_MS)
        resetToHome()
        delay(UI_SETTLE_DELAY_MS)
    }

    // Consent-стены (welcome/permission) — см. handleConsentWalls + ConsentWallHandler
    // ═════════════════════════════════════════════════════════════════════
    /** Подпись последней нажатой кнопки диалога: идёт в лог стены (`tapped='…'`). */
    @Volatile
    private var lastDialogTapText: String = ""

    /** Мост нажатий для ConsentWallHandler (поиск кликабельного узла по текстам). */
    private val consentTapBridge = object : ConsentWallHandler.TapBridge {
        override val lastTappedText: String get() = lastDialogTapText

        override suspend fun tapByTexts(texts: List<String>): Boolean = tapSystemDialogButton(texts)

        override suspend fun tapEnabledByTexts(texts: List<String>): Boolean =
            tapSystemDialogButton(texts, requireEnabled = true)

        override suspend fun tapDialogButtonByTexts(
            texts: List<String>,
            avoidTexts: List<String>
        ): Boolean = tapSystemDialogButton(texts, avoidTexts = avoidTexts)

        override suspend fun tapEnabledDialogButtonByTexts(
            texts: List<String>,
            avoidTexts: List<String>
        ): Boolean = tapSystemDialogButton(texts, requireEnabled = true, avoidTexts = avoidTexts)

        override suspend fun tapByIds(ids: List<String>): Boolean = tapSystemNodeByIds(ids)

        override suspend fun tapLabelByTexts(
            texts: List<String>,
            avoidTexts: List<String>
        ): Boolean = tapLabelCenterByTexts(texts, avoidTexts)

        /** Системный BACK — закрытие обманки/промо без кнопки закрытия в дереве. */
        override suspend fun pressBack(): Boolean {
            this@SimpleRunner.pressBack()
            return true
        }

        /** Свайп вверх по центру экрана: закрытие полноэкранного гайда-жеста. */
        override suspend fun swipeUp(): Boolean {
            val screen = displayBounds()
            val cx = screen.width() / 2f
            return performGesture(cx, screen.height() * 0.72f, cx, screen.height() * 0.28f, 320)
        }

        /**
         * Снятие отметки с чекбоксов персонализации до согласия. Отметку проверяем
         * после тапа по тому же узлу: MIUI-чекбокс может не отреагировать на
         * ACTION_CLICK, и тогда согласие не должно считаться «чистым».
         */
        override suspend fun uncheckCheckboxes(entries: List<Pair<String, String>>): List<String> {
            if (entries.isEmpty()) return emptyList()
            val root = service.rootInActiveWindow ?: return emptyList()
            val unchecked = ArrayList<String>(entries.size)
            for ((id, label) in entries) {
                val node = NodeTree.findAllInTree(root, predicate = { n ->
                    val rid = n.viewIdResourceName ?: ""
                    rid.isNotEmpty() && rid.endsWith(id, ignoreCase = true)
                }).firstOrNull { it.isCheckable }
                if (node == null) {
                    AppLog.i(TAG, "consent: uncheck id not found id=$id")
                    continue
                }
                if (!node.isChecked) {
                    recycleNode(node)
                    continue
                }
                val clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                delay(UNCHECK_SETTLE_DELAY_MS)
                if (clicked && !node.isChecked) unchecked.add(label)
                recycleNode(node)
            }
            recycleNode(root)
            AppLog.i(TAG, "consent: uncheck ids=${entries.map { it.first }} unchecked=$unchecked")
            return unchecked
        }
    }

    /**
     * Единая точка входа для системных диалогов: welcome-стены и
     * runtime-permission запросы по consentPolicy (deny по умолчанию).
     *
     * Опрос ограничен [MAX_WALL_MISSES_PER_STEP] пустыми чтениями на шаг: обработчик
     * зовётся до 20 раз за шаг, и каждый вызов на экране без стены стоил ~0,9 с —
     * dismiss-стена `cause=network` держала browser_sys 9 с в откате (прогон 23–24.10).
     */
    /** Пустые опросы стен в ТЕКУЩЕМ исполнении шага. */
    private var wallMissesForStep = 0

    /** Нота о пропуске опроса — один раз на исполнение шага. */
    private var wallSkipNotedForStep = false

    /**
     * Бюджет итераций `not_found` одной классификации в ТЕКУЩЕМ исполнении шага: дорогие
     * повторы классифицированной, но не закрытой стены (см. [ConsentWallHandler.NotFoundBudget]).
     */
    internal val wallNotFoundBudget = ConsentWallHandler.NotFoundBudget()

    /**
     * Начало исполнения шага: лимит стен действует на ИСПОЛНЕНИЕ шага, не на прогон и не
     * на фазу. SimpleRunner — один экземпляр на сервис, поэтому без сброса шаг, исчерпавший
     * лимит в форварде, в откате не получил бы ни одного опроса (а стены в откате дороги).
     * Бюджет `not_found` сбрасывается по той же причине: это бюджет ИСПОЛНЕНИЯ, а не прогона.
     */
    internal fun onStepExecutionStart() {
        wallMissesForStep = 0
        wallSkipNotedForStep = false
        wallNotFoundBudget.reset()
        lastLevelRetryClaimed = false
    }

    /** Разрешён ли опрос стен: лимит пустых чтений на исполнение шага. internal — для тестов. */
    internal fun wallPollAllowed(): Boolean = wallMissesForStep < MAX_WALL_MISSES_PER_STEP

    /**
     * Опрос стен разрешён, если на экране СТРУКТУРНЫЙ диалог — даже когда лимит пустых
     * чтений исчерпан.
     *
     * Лимит экономит бюджет шага на экранах без стены, но стена появляется ПОСЛЕ нашего
     * тапа: в откате msa три пустых опроса навигации съедали лимит, и стена согласия
     * («Предоставление разрешения», кнопки «Выход»/«Согласен») не классифицировалась —
     * шаг падал `consent_not_confirmed` вместо восстановления (прогон 25.10,
     * `reverse_consent attempt=1..3 walls=0`). internal — для тестов.
     */
    internal fun shouldPollWalls(structuralDialog: Boolean): Boolean =
        structuralDialog || wallPollAllowed()

    /**
     * Учёт опроса: находка сбрасывает счётчик, промах копит его ТОЛЬКО у классифицированной
     * стены (`markers>0 || dialog`). Пустое чтение (стены на экране нет) лимит не тратит: до
     * A.2 три пустых опроса навигации съедали бюджет шага, и настоящая стена, вставшая после
     * перехода/тапа, уже не опрашивалась (прогон rmvo4kau2: 20+ нот
     * `wall_poll_skipped markers=0 dialog=false` на шагах без стен).
     */
    internal fun registerWallPollResult(handled: Int, wallClassified: Boolean) {
        when {
            handled > 0 -> wallMissesForStep = 0
            wallClassified -> wallMissesForStep++
        }
    }

    /**
     * Нота о пропуске опроса — один раз на исполнение шага: обработчик зовётся до ~20 раз,
     * и повторная запись давала бы столько же одинаковых строк. `markers` отвечает на вопрос
     * «видна ли стена уже сейчас»: одно чтение текста экрана при первом пропуске.
     *
     * A.2: лимит тратится только классифицированными стенами, поэтому `markers>0` в этой ноте
     * означает «стена видна, а опросы кончились» — такой случай снимается дампом
     * `wall_skipped_with_markers` (один на случай ЗА ПРОГОН, см. [claimSnapshotCase]).
     */
    private suspend fun noteWallPollSkipped(step: SimpleSteps.Step) {
        if (wallSkipNotedForStep) return
        wallSkipNotedForStep = true
        val markers = wallMarkerHits()
        // Структурный признак обязателен: маркеры лексикона встречаются и в тексте целевых
        // экранов (drawer/настройки содержат «Условия использования»), поэтому по ним одним
        // нельзя судить, была ли стена (carousel: markers=3 и при этом OK toggled, 25.10).
        val dialog = wallDialogNow()
        StepDiagnostics.note(
            step.id,
            "CONSENT",
            "wall_poll_skipped skipped=$wallMissesForStep markers=$markers dialog=$dialog " +
                "screen=${activePackage() ?: "-"}"
        )
        if (markers > 0) {
            captureMissingDialogSnapshot(step, REASON_WALL_SKIPPED_WITH_MARKERS)
        }
    }

    /** Экран структурно диалог или рекламная стена (а не просто текст с теми же словами). */
    private fun wallDialogNow(): Boolean {
        if (runCatching { ConsentWallHandler.isAdScreenNow(service) }.getOrDefault(false)) {
            return true
        }
        val root = runCatching { service.rootInActiveWindow }.getOrNull() ?: return false
        val isDialog = runCatching { ConsentWallHandler.isAlertDialog(root) }.getOrDefault(false)
        recycleNode(root)
        return isDialog
    }

    /** Сколько маркеров стен из каталога видно на экране (включая popup-окна). */
    private fun wallMarkerHits(): Int {
        val text = currentScreenText()
        if (text.isBlank()) return 0
        val markers = SemanticCatalog.welcomeMarkers() + SemanticCatalog.permissionMarkers()
        return markers.count { TextMatcher.normalizedContains(text, it) }
    }

    private suspend fun handleConsentWalls(step: SimpleSteps.Step): Int {
        // Структурный диалог опрашиваем ВСЕГДА: лимит пустых чтений экономит бюджет шага на
        // экранах БЕЗ стены, а стена появляется после нашего тапа — когда лимит уже
        // израсходован навигацией (see [shouldPollWalls]).
        val structural = wallDialogNow()
        if (!shouldPollWalls(structural)) {
            noteWallPollSkipped(step)
            return 0
        }
        val handled = ConsentWallHandler.handleUntilSettled(
            service = service,
            bridge = consentTapBridge,
            stepId = step.id,
            stepConsentTexts = SemanticCatalog.consentTexts(step.id),
            // Confirm-тексты шага: диалог, который ведёт сам шаг (msa «Отозвать»),
            // generic-закрытие не трогает.
            stepConfirmTexts = confirmTextsFor(step),
            // Владелец диалога = пакет-цель шага: это диалог самого приложения.
            stepPackages = stepPackagesFor(step),
            // Подписи приложений-целей: MIUI-контроллер разрешений просит доступ
            // «приложению Проводник» — по подписи понимаем, что это доступ для
            // шага, и разрешаем (иначе приложение не пускает дальше).
            stepLabels = stepPackagesFor(step).mapNotNull { appLabel(it) },
            // Welcome-стены запрещены шагам с RouteScript (Проводник): их рабочие
            // экраны совпадают словами с welcomeActions (прогон rmumuqr53).
            allowWelcome = SemanticCatalog.welcomeAllowed(step.id),
            maxIterations = SemanticCatalog.maxConsentIterations(
                step.id,
                SemanticCatalog.maxConsentIterationsPolicy()
            ),
            isCancelled = { cancelled },
            // A.2: бюджет `not_found` одной классификации на ИСПОЛНЕНИЕ шага — состояние в
            // раннере, потому что исполнение шага это серия вызовов обработчика.
            notFoundBudget = wallNotFoundBudget
        )
        // Пустой структурный опрос лимит не копит: диалог на экране — не «пустое чтение»
        // (иначе чужая стена, которую политика не трогает, съедала бы бюджет шага).
        // Промах копит только КЛАССИФИЦИРОВАННАЯ стена (`markers>0`): текст экрана читается
        // один раз и только на пути промаха (при находке лимит просто сбрасывается).
        if (!structural) {
            val markers = if (handled == 0) wallMarkerHits() else 0
            registerWallPollResult(handled, wallClassified = markers > 0)
        }
        if (handled > 0) {
            // Стена только что закрыта: короткий опрос вместо фиксированной паузы —
            // как только рекламного/диалогового экрана нет, идём дальше.
            waitFor(
                stepId = step.id,
                reason = WAIT_UI_SETTLE,
                timeoutMs = UI_SETTLE_DELAY_MS,
                pollMs = WAIT_POLL_FAST_MS
            ) { !ConsentWallHandler.isAdScreenNow(service) }
        }
        return handled
    }

    /** Тексты поиска: keywords каталога + deprecated legacy searchTexts. */
    private fun searchTextsFor(step: SimpleSteps.Step): List<String> = SemanticCatalog.keywords(
        step.id,
        AdaptiveCatalog.mergeSearchTexts(service, step.id, step.searchTexts)
    )

    /** Тексты подтверждения: каталог + вариантный каталог + legacy. */
    private fun confirmTextsFor(step: SimpleSteps.Step): List<String> = SemanticCatalog.confirmTexts(
        step.id,
        AdaptiveCatalog.mergeConfirmTexts(service, step.id, step.confirmTexts)
    )

    /** Тексты кнопки-действия (экран без тумблера): каталог + вариантный каталог. */
    private fun tapFallbackTextsFor(step: SimpleSteps.Step): List<String> =
        SemanticCatalog.tapFallbackTexts(
            step.id,
            AdaptiveCatalog.mergeTapFallbackTexts(service, step.id, step.tapFallbackTexts)
        )

    /**
     * Маршрут навигации. Приоритет источников: `route` (RouteScript варианта — ровно
     * проверенные руками интенты и тапы) → `variants[].drillPath` (явно совпавший
     * вариант ОС) → legacy-путь + `fallbackDrillPath`-подсказки каталога.
     * Поведение cn_hyperos (базовые поля) не меняется.
     */
    private fun semanticDrillPath(
        step: SimpleSteps.Step,
        legacyPath: List<List<String>>
    ): List<List<String>> {
        val variantPath = SemanticCatalog.variantDrillPath(step.id)
        if (variantPath.isNotEmpty()) return variantPath
        val semantic = SemanticCatalog.fallbackDrillPath(step.id)
        if (semantic.isEmpty()) return legacyPath
        val seen = HashSet<String>()
        val result = ArrayList<List<String>>(legacyPath.size + semantic.size)
        for (level in legacyPath + semantic) {
            if (seen.add(level.joinToString("\u0001"))) result.add(level)
        }
        return result
    }

    /** launchPackage: legacy-значение главнее, каталог дополняет. */
    private fun applySemanticLaunchPackage(step: SimpleSteps.Step): SimpleSteps.Step {
        if (step.launchPackage != null) return step
        val fromCatalog = SemanticCatalog.launchPackage(step.id) ?: return step
        AppLog.i(TAG, "semantic launchPackage for ${step.id}: $fromCatalog")
        return step.copy(launchPackage = fromCatalog)
    }

    /**
     * Кнопка диалога по тексту — для отсчётных подтверждений (msa «Отозвать (N с)»).
     *
     * Прежний поиск брал первый узел, чей текст содержит confirm-текст, и им
     * оказывалось СООБЩЕНИЕ диалога («…Отозвать разрешение?»): тап уходил по его
     * координатам, кнопка не нажималась, шаг падал `revoke_not_confirmed`
     * (прогон rmua0pt7i: экран всё ещё показывал «Отозвать (6 с)»).
     *
     * Порядок: кнопка с точной подписью (после снятия отсчётного хвоста) →
     * кнопка по роли (class Button / id button1|button2|button3).
     */
    internal fun findDialogConfirmButton(
        root: AccessibilityNodeInfo?,
        texts: List<String>
    ): AccessibilityNodeInfo? {
        root ?: return null
        val exact = NodeTree.findAllInTree(root, predicate = { node ->
            // Только КНОПКА, не заголовок/сообщение диалога. MIUI-подпись
            // «Отзыв разрешения» есть и в confirmTexts, и на заголовке диалога:
            // прежний отбор брал заголовок, `clickableAncestorOrSelf` возвращал
            // контейнер диалога (parentPanel) — тап уходил по пустому месту, отзыв
            // не подтверждался (прогон rmusp726z: шаг msa → revoke_not_confirmed).
            node.isEnabled &&
                !isDialogMarkerNode(node, emptyList()) &&
                (node.isClickable || isDialogButtonNode(node)) &&
                isCountdownConfirmLabel(buttonLabel(node), texts)
        }).firstOrNull()
        if (exact != null) return clickableAncestorOrSelf(exact) ?: exact
        val byRole = NodeTree.findAllInTree(root, predicate = { node ->
            node.isEnabled && isDialogButtonNode(node) && matchesAny(node, texts)
        }).firstOrNull()
        return byRole?.let { clickableAncestorOrSelf(it) ?: it }
    }

    /** Подпись узла: text или contentDescription (MIUI часть кнопок подписывает только описанием). */
    private fun buttonLabel(node: AccessibilityNodeInfo): String? =
        node.text?.toString()?.takeIf { it.isNotBlank() }
            ?: node.contentDescription?.toString()?.takeIf { it.isNotBlank() }

    /** Отсчётный текст MIUI: «Отозвать (9 с)», «Revoke (9s)» — кнопка ещё неактивна. */
    internal fun isCountdownLabel(label: String?): Boolean =
        COUNTDOWN_LABEL_REGEX.containsMatchIn(TextMatcher.normalize(label))

    /** Подпись кнопки совпадает с confirm-текстом после снятия отсчётного хвоста. */
    internal fun isCountdownConfirmLabel(label: String?, texts: List<String>): Boolean {
        if (label == null) return false
        val stripped = COUNTDOWN_LABEL_REGEX.replace(TextMatcher.normalize(label), "").trim()
        if (stripped.isEmpty()) return false
        return texts.any { TextMatcher.normalize(it) == stripped }
    }

    private suspend fun tapSystemDialogButton(
        texts: List<String>,
        requireEnabled: Boolean = false,
        avoidTexts: List<String> = emptyList()
    ): Boolean {
        val root = service.rootInActiveWindow ?: return false
        val node = findDialogButton(root, texts, avoidTexts, requireEnabled)
        if (node != null) {
            val label = node.text?.toString() ?: node.contentDescription?.toString()
            // Кнопки установки/обновления/скачивания не нажимаем НИКОГДА (инцидент
            // 06.10.2026: тап по такой кнопке магазина запустил пачку установок).
            if (isInstallBlockedLabel(label)) {
                AppLog.w(TAG, "consent: blocked install/update button '$label'")
                recycleNode(node); recycleNode(root)
                return false
            }
            // Машинный запрет по id: «Начать» в «Безопасности» запускает оптимизацию MIUI,
            // которая убивает процесс приложения (прогон rmvo4c03j). Лучше незакрытая стена,
            // чем убитый прогон.
            if (isBlockedConsentTarget(node.viewIdResourceName)) {
                AppLog.w(TAG, "consent: blocked action id '${node.viewIdResourceName}'")
                recycleNode(node); recycleNode(root)
                return false
            }
            // Подпись нажатой кнопки идёт в лог стены (`tapped='Согласен'`).
            lastDialogTapText = TextMatcher.normalize(label.orEmpty())
            val tapped = tapNode(node)
            recycleNode(node); recycleNode(root)
            if (!tapped && requireEnabled) AppLog.w(TAG, "consent: button found but not tappable")
            return tapped
        }
        recycleNode(root)
        return false
    }

    /**
     * Тап по узлу, resource-id которого заканчивается одним из [ids]: крестик обманки
     * («upgrade_x_out» у апдейт-промпта GetApps) своей подписи не имеет, текстом его
     * не найти — закрываем по id. Кнопка «Обновить» не нажимается: её id в списке нет.
     */
    /**
     * Кнопка диалога, которую обработчик согласия не нажимает НИКОГДА (машинный список
     * `consentPolicy.blockedActionIds`). `com.miui.securitycenter:id/btn_action` («Начать»)
     * запускает оптимизацию MIUI, которая убивает процесс приложения (прогон rmvo4c03j).
     */
    internal fun isBlockedConsentTarget(viewId: String?): Boolean {
        val id = viewId ?: return false
        if (id.isEmpty()) return false
        return SemanticCatalog.blockedActionIds().any { id.endsWith(it, ignoreCase = true) }
    }

    private suspend fun tapSystemNodeByIds(ids: List<String>): Boolean {
        if (ids.isEmpty()) return false
        val root = service.rootInActiveWindow ?: return false
        val node = NodeTree.findAllInTree(root, predicate = { n ->
            val id = n.viewIdResourceName ?: ""
            id.isNotEmpty() && !isBlockedConsentTarget(id) &&
                ids.any { id.endsWith(it, ignoreCase = true) }
        }).firstOrNull { clickableAncestorOrSelf(it) != null }
        if (node == null) {
            recycleNode(root)
            AppLog.i(TAG, "consent: close id not found ids=$ids")
            return false
        }
        val target = clickableAncestorOrSelf(node) ?: node
        val tapped = tapNode(target)
        if (target !== node) recycleNode(target)
        recycleNode(node)
        recycleNode(root)
        AppLog.i(TAG, "consent: close by id ids=$ids ok=$tapped")
        return tapped
    }

    /**
     * Кнопка диалога: сначала узлы с button-ролью (button1/2/3 или класс Button),
     * затем прочие кликабельные. Узлы-маркеры ([avoidTexts]) и узлы заголовка/
     * сообщения не нажимаются никогда: «Закрыть принудительно?» ранее «закрывалось»
     * тапом по собственному заголовку (прогон rmu8lzcu9, filemanager).
     */
    private fun findDialogButton(
        root: AccessibilityNodeInfo?,
        texts: List<String>,
        avoidTexts: List<String>,
        requireEnabled: Boolean
    ): AccessibilityNodeInfo? {
        root ?: return null
        val button = findInTree(root) { node ->
            isDialogButtonNode(node) &&
                matchesAny(node, texts) &&
                !isDialogMarkerNode(node, avoidTexts) &&
                (!requireEnabled || node.isEnabled)
        }
        if (button != null) return clickableAncestorOrSelf(button) ?: button
        val fallback = findInTree(root) { node ->
            !isDialogMarkerNode(node, avoidTexts) &&
                matchesAny(node, texts) &&
                (!requireEnabled || node.isEnabled) &&
                clickableAncestorOrSelf(node) != null
        }
        return fallback?.let { clickableAncestorOrSelf(it) }
    }

    /** Заголовок, сообщение или маркер диалога — по таким узлам не тапаем. */
    private fun isDialogMarkerNode(node: AccessibilityNodeInfo, avoidTexts: List<String>): Boolean {
        val id = node.viewIdResourceName ?: ""
        if (id.endsWith("alertTitle") || id.endsWith("message")) return true
        return avoidTexts.isNotEmpty() && NodeTree.matchesAny(node, avoidTexts)
    }

    /** Button-роль: id кнопки AlertDialog или класс android.widget.Button. */
    private fun isDialogButtonNode(node: AccessibilityNodeInfo): Boolean {
        val id = node.viewIdResourceName ?: ""
        if (id.endsWith("button1") || id.endsWith("button2") || id.endsWith("button3")) return true
        return node.className?.toString()?.contains("Button", ignoreCase = true) == true
    }

    /**
     * Самая правая кликабельная иконка заголовка без текста и описания: верхняя зона
     * (1/8 высоты окна) и правая пятая часть ширины — шестерёнка настроек Mi Apps
     * среди таких же иконок (колокольчик левее).
     */
    /** На экране есть пустая кликабельная иконка заголовка: шапка приложения отрисовалась. */
    private fun screenHasBlankHeaderIcon(): Boolean {
        val root = service.rootInActiveWindow ?: return false
        val found = findTopRightBlankNode(root)
        recycleNode(root)
        if (found != null) recycleNode(found)
        return found != null
    }

    /**
     * Опрос пустой кликабельной иконки заголовка с возвратом узла: одна попытка с
     * ограниченным окном (бюджет шага не выжигаем), узел не найден — null.
     */
    private suspend fun awaitBlankHeaderIcon(
        step: SimpleSteps.Step,
        timeoutMs: Long
    ): AccessibilityNodeInfo? {
        val ready = waitFor(
            stepId = step.id,
            reason = WAIT_UI_SETTLE,
            timeoutMs = timeoutMs,
            pollMs = WAIT_POLL_FAST_MS
        ) { screenHasBlankHeaderIcon() }
        if (!ready) return null
        val fresh = service.rootInActiveWindow ?: return null
        val found = findTopRightBlankNode(fresh)
        recycleNode(fresh)
        return found
    }

    private fun findTopRightBlankNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val toolbar = findToolbarNode(root) ?: return null
        val tb = Rect()
        toolbar.getBoundsInScreen(tb)
        // Кандидаты — кликабельные потомки ЗАГОЛОВКА с пустыми text/desc, лежащие внутри
        // его bounds: зона поиска задаётся узлом заголовка, а не долями окна (требование
        // владельца: позиционные тапы по расчётным точкам экрана — архитектурный долг).
        val candidates = NodeTree.findAllInTree(toolbar, predicate = { node ->
            val b = Rect()
            node.getBoundsInScreen(b)
            node.isClickable &&
                node.text.isNullOrBlank() &&
                node.contentDescription.isNullOrBlank() &&
                b.width() > 0 &&
                tb.contains(b)
        })
        val chosen = candidates.maxByOrNull { node ->
            val b = Rect()
            node.getBoundsInScreen(b)
            b.right
        }
        candidates.forEach { if (it !== chosen) recycleNode(it) }
        if (toolbar !== root) recycleNode(toolbar)
        return chosen
    }

    /**
     * Узел заголовка/тулбара: сначала по resource-id тулбара (нативные экраны), иначе —
     * верхний контейнер ограниченной высоты, содержащий и подпись экрана, и кликабельную
     * пустую иконку (WebView-профиль Mi Apps: полоса «Защита приложений» + иконки, дамп
     * diagnostic_snapshot_getapps_*.json). Доли окна используются ТОЛЬКО как верхняя
     * граница высоты полосы заголовка относительно высоты самого окна, все зоны поиска —
     * bounds найденных узлов; тап идёт по bounds выбранной иконки.
     */
    private fun findToolbarNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        NodeTree.findInTree(root, predicate = { node ->
            val id = node.viewIdResourceName ?: ""
            id.endsWith("action_bar") || id.endsWith("toolbar") || id.endsWith("app_bar") ||
                id.endsWith("title_bar") || id.endsWith("toolbar_container")
        })?.let { return it }
        val window = Rect()
        root.getBoundsInScreen(window)
        val candidates = NodeTree.findAllInTree(root, predicate = { node ->
            val b = Rect()
            node.getBoundsInScreen(b)
            b.top <= window.height() / 8 &&
                b.height() in 1..(window.height() / 4) &&
                node.childCount > 0 &&
                containsBlankClickable(node) &&
                containsLabelText(node)
        })
        // Ближайший к реальной полосе заголовка контейнер — самый низкий из подходящих.
        val toolbar = candidates.minByOrNull { node ->
            val b = Rect()
            node.getBoundsInScreen(b)
            b.height()
        }
        candidates.forEach { if (it !== toolbar) recycleNode(it) }
        return toolbar
    }

    /** Внутри [node] есть кликабельный потомок без текста и описания (иконка заголовка). */
    private fun containsBlankClickable(node: AccessibilityNodeInfo): Boolean =
        NodeTree.findInTree(node, predicate = { child ->
            child.isClickable && child.text.isNullOrBlank() && child.contentDescription.isNullOrBlank()
        }) != null

    /** Внутри [node] есть потомок с непустой подписью (заголовок экрана). */
    private fun containsLabelText(node: AccessibilityNodeInfo): Boolean =
        NodeTree.findInTree(node, predicate = { child -> !child.text.isNullOrBlank() }) != null

    /** Пакеты-цели шага: владелец такого диалога = само приложение шага. */
    private fun stepPackagesFor(step: SimpleSteps.Step): List<String> =
        (listOfNotNull(step.launchPackage) + SemanticCatalog.requiredPackages(step.id) + step.requiredPackages)
            .distinct()

    // ─── Navigation & Utilities ───────────────────────────────────────────
    private suspend fun resetSettingsToRoot(): Boolean {
        try {
            service.startActivity(
                Intent(Settings.ACTION_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            )
        } catch (e: Exception) {
            AppLog.w(TAG, "resetSettingsToRoot: startActivity failed: ${e.message}")
            return false
        }
        // Опрос корня Настроек вместо фиксированных 1600 мс: как только корень на
        // экране — идём дальше (шаги Настроек вызывают это постоянно).
        waitFor(
            stepId = currentStepId ?: SETTINGS_PACKAGE,
            reason = WAIT_UI_SETTLE,
            timeoutMs = CONTENT_WAIT_MS,
            pollMs = WAIT_POLL_MS
        ) { isSettingsRoot() }
        // Корень подтверждается совпадением >= 2 маркеров одновременно;
        // если ACTION_SETTINGS открыл не корень — возвращаемся назад (до 5 раз).
        repeat(5) {
            if (isSettingsRoot()) return true
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            delay(UI_SETTLE_DELAY_MS)
        }
        return isSettingsRoot()
    }

    /** Корень Настроек: совпадение >= 2 маркеров одновременно (не одного). */
    private fun isSettingsRoot(): Boolean {
        val root = service.rootInActiveWindow ?: return false
        val text = collectAllText(root)
        recycleNode(root)
        val markers = listOf(
            "Поиск настроек", "О телефоне", "Настройки",
            "SIM-карты и мобильные сети", "Wi-Fi", "Bluetooth"
        )
        return markers.count { TextMatcher.normalizedContains(text, it) } >= 2
    }

    private suspend fun resetToHome(): Boolean {
        // GLOBAL_ACTION_HOME — нативный переход домой; в отличие от
        // ACTION_MAIN+CATEGORY_HOME не вызывает resolver «Главный экран по умолчанию».
        val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        waitFor(
            stepId = currentStepId ?: "home",
            reason = WAIT_UI_SETTLE,
            timeoutMs = HOME_SETTLE_WAIT_MS,
            pollMs = WAIT_POLL_FAST_MS
        ) { isLauncherDesktop() }
        // MIUI помнит последнюю страницу лаунчера: если это лента виджетов (App Vault),
        // папок рабочего стола на экране нет — шаг `folder_recommendations` видел
        // candidates=0 (прогон rmuk1h2al). Уводим на главную страницу: сначала повторным
        // HOME, при упорной ленте — свайпом влево (лента живёт слева от первой страницы).
        repeat(2) {
            if (!isAppVaultVisible()) return ok
            AppLog.i(TAG, "resetToHome: launcher on App Vault — returning to desktop page")
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            waitFor(
                stepId = currentStepId ?: "home",
                reason = WAIT_UI_SETTLE,
                timeoutMs = HOME_SETTLE_WAIT_MS,
                pollMs = WAIT_POLL_FAST_MS
            ) { isLauncherDesktop() }
        }
        if (isAppVaultVisible()) {
            val screen = displayBounds()
            performGesture(
                screen.width() * 0.9f, screen.height() * 0.6f,
                screen.width() * 0.1f, screen.height() * 0.6f,
                250
            )
            waitFor(
                stepId = currentStepId ?: "home",
                reason = WAIT_UI_SETTLE,
                timeoutMs = HOME_SETTLE_WAIT_MS,
                pollMs = WAIT_POLL_FAST_MS
            ) { isLauncherDesktop() }
        }
        return ok
    }

    /** Лаунчер на переднем плане и это НЕ лента виджетов (рабочий стол для папок). */
    private fun isLauncherDesktop(): Boolean {
        val fg = activePackage() ?: return false
        if (fg !in LAUNCHER_PACKAGES) return false
        return !isAppVaultVisible()
    }

    /**
     * Исполняет явный сценарий маршрута шага: интенты и тапы ровно в заданном порядке
     * (без merge-логики и без guard'ов «корень Настроек»/«чужой экран»). Возвращает
     * true, если маршрут дошёл до целевого экрана — тумблер ищет общий хвост шага;
     * false — вызывающий продолжает авто-навигацией (маршрут = подсказка).
     */
    internal suspend fun executeRouteScript(
        step: SimpleSteps.Step,
        route: List<SemanticCatalog.RouteItem>
    ): Boolean {
        // Готовность экрана входа по КОНКРЕТНОМУ id, а не по «успел ли за N секунд»:
        // Mi Apps сначала показывает сплэш (`web_view_lazy_load_wrapper`), и тапы
        // маршрута уходили в пустоту (прогон rmuvlyyor: getapps).
        val readyIds = SemanticCatalog.entryReadyIds(step.id)
        if (readyIds.isNotEmpty()) {
            awaitEntryReadyId(step.id, readyIds, ROUTE_ENTRY_READY_WAIT_MS)
        }
        // Один BACK на маршрут: подъём вложенного экрана к корню — восстановление уровня,
        // а не навигация; повторные BACK внутри одного маршрута запрещены.
        var backUsed = false
        for ((index, item) in route.withIndex()) {
            if (cancelled) return false
            if (!awaitOverlayReadyOrPause()) return false
            // Промо-диалог может всплыть ПОСРЕДИ маршрута (Проводник: «Новая функция
            // Доступна темная тема!» встала между 1/4 и 2/4 и перекрыла дерево —
            // прогон rmuod5cmm: route 2/4 more_action_btn ok=false без тапа).
            handleConsentWalls(step)
            val ok = when {
                item.intent != null -> {
                    // Пакет пункта маршрута: у deep-link шага нет launchPackage, а без пакета
                    // интент уходит неявным (parseRouteIntent не ставит setPackage) и CLEAR_TOP
                    // не выставляется — тот же класс, что «текстовое подтверждение» входа.
                    val itemPkg = item.confirmPackage.firstOrNull() ?: step.launchPackage
                    startRouteIntent(
                        item.intent,
                        clearTop = isTargetAppForeground(itemPkg.orEmpty()),
                        pkg = itemPkg
                    )
                }
                item.scroll -> {
                    scrollDownOnce()
                    true
                }
                item.tapText != null -> tapRouteNode(step, text = item.tapText)
                item.tapDesc != null -> tapRouteNode(step, desc = item.tapDesc)
                item.tapId != null ->
                    tapRouteNode(step, id = item.tapId, idIndex = item.tapIdIndex, routeIndex = index + 1)
                item.tapTopRightBlank -> tapRouteNode(step, topRightBlank = true)
                else -> false
            }
            // Подпись экрана до действия — база для «экран изменился» у тап/скролл-шагов.
            val beforeActionText = if (item.intent == null) currentScreenText() else ""
            // Один ретрай тапа по тексту через 400 мс: drawer/список MIUI анимируется,
            // и первый тап может прийтись мимо строки (прогон rmumuqr53: route
            // filemanager 3/4 «Настройки» и 4/4 «Информация» = ok=false).
            var retried = false
            val finalOk = if (!ok && (item.tapText != null || item.tapDesc != null)) {
                // Ждём появления узла (или короткий settle), а не слепые 400 мс.
                waitFor(
                    stepId = step.id,
                    reason = WAIT_UI_SETTLE,
                    timeoutMs = ROUTE_TAP_RETRY_WAIT_MS,
                    pollMs = WAIT_POLL_FAST_MS
                ) { routeNodePresent(item) }
                retried = true
                if (item.tapText != null) tapRouteNode(step, text = item.tapText)
                else tapRouteNode(step, desc = item.tapDesc!!)
            } else {
                ok
            }
            // Узел по id/тексту не найден (перекрыт диалогом или на другой сборке отдан
            // без id): пробуем запасной поиск по content-description.
            val fallbackOk = if (!finalOk && item.fallbackDesc != null) {
                AppLog.w(
                    TAG,
                    "route ${step.id}: ${index + 1}/${route.size} node_not_found " +
                        "id='${item.tapId.orEmpty()}' — retry desc='${item.fallbackDesc}'"
                )
                tapRouteNode(step, desc = item.fallbackDesc)
            } else {
                false
            }
            // Вложенный экран вместо корня: Mi Браузер открывается на последнем под-экране
            // («Безопасность»), пункт маршрута там отсутствует, а список не скроллится
            // (прогон rmvjqdfrt: browser_sys not_applicable и в форварде, и в откате).
            // Один BACK поднимает к корню; пункт после него ищется заново.
            val restoredOk = if (!finalOk && !fallbackOk && !backUsed && item.intent == null &&
                !onTargetScreen(step) && isForegroundStepPackage(step)
            ) {
                backUsed = true
                AppLog.i(
                    TAG,
                    "route ${step.id}: ${index + 1}/${route.size} item missing on sub-screen — back to root"
                )
                StepDiagnostics.note(step.id, "ROUTE", "level_restore step=${index + 1}")
                pressBack()
                waitFor(
                    stepId = step.id,
                    reason = WAIT_UI_SETTLE,
                    timeoutMs = ROUTE_TAP_RETRY_WAIT_MS,
                    pollMs = WAIT_POLL_FAST_MS
                ) { routeNodePresent(item) }
                val retapped = when {
                    item.tapText != null -> tapRouteNode(step, text = item.tapText)
                    item.tapDesc != null -> tapRouteNode(step, desc = item.tapDesc)
                    item.tapId != null ->
                        tapRouteNode(step, id = item.tapId, idIndex = item.tapIdIndex, routeIndex = index + 1)
                    else -> false
                }
                if (retapped) {
                    AppLog.i(TAG, "route ${step.id}: level restored after back step=${index + 1}")
                }
                retapped
            } else {
                false
            }
            val resolvedOk = finalOk || fallbackOk || restoredOk
            val what = item.intent ?: item.tapText ?: item.tapDesc ?: item.tapId ?: "scroll"
            val via = buildString {
                if (retried) append(" retry=true")
                if (fallbackOk) append(" fallback=desc")
                if (restoredOk) append(" restored=back")
            }
            AppLog.i(
                TAG,
                "route ${step.id}: ${index + 1}/${route.size} '$what' ok=$resolvedOk$via"
            )
            StepDiagnostics.note(
                step.id,
                "ROUTE",
                "step=${index + 1} what='$what' ok=$resolvedOk$via"
            )
            // R2-2: intent-шаг обязан открыться. Не открылся (ActivityNotFound на чужой
            // сборке: карусель без fashiongallery) — на чужом экране тумблер не ищем:
            // маршрут честно отдаёт false, вызывающий уходит в авто-навигацию.
            if (item.intent != null && !resolvedOk) {
                AppLog.w(
                    TAG,
                    "route ${step.id}: ${index + 1}/${route.size} intent failed '$what' — fallback to auto-nav"
                )
                StepDiagnostics.note(step.id, "ROUTE", "intent_failed what='$what'")
                return false
            }
            // Ожидание после действия маршрута — опрос с ранним выходом. Intent-шаг ждёт
            // подтверждения целевого экрана (маркеры/пакет каталога; подтверждённым
            // экраном сразу уходит идущая следом [confirmRouteIntentScreen]), тап/скролл —
            // смены подписи экрана. Слепая пауза item.waitMs (до 3 с) больше не тратится
            // на уже готовом экране, а её значение осталось верхним лимитом.
            if (item.intent != null) {
                // Стена первого запуска встаёт ПОВЕРХ целевого экрана (Проводник:
                // «Добро пожаловать в Проводник»): закрываем её ДО окна подтверждения,
                // иначе окно съедается стеной, маршрут уходит в relaunch и fallback
                // (прогон rmuvlyyor: route_confirm 3.1 c hit=false → accepted →
                // screen_unconfirmed → fallback_to_auto_nav).
                handleConsentWalls(step)
                awaitRouteScreen(step, item, item.waitMs)
            } else {
                waitFor(
                    stepId = step.id,
                    reason = WAIT_UI_SETTLE,
                    timeoutMs = item.waitMs,
                    pollMs = WAIT_POLL_FAST_MS
                ) { currentScreenText() != beforeActionText }
            }
            // Промо/обманка может всплыть и на самом экране маршрута (GetApps: «Доступно
            // обновление») — закрываем её ДО следующего действия, иначе тап уходит в стену,
            // а шаг объявляется неприменимым (прогон rmulhb4yq).
            val walls = handleConsentWalls(step)
            if (walls > 0) {
                AppLog.i(TAG, "route ${step.id}: consent walls handled=$walls before next action")
                waitFor(
                    stepId = step.id,
                    reason = WAIT_UI_SETTLE,
                    timeoutMs = UI_SETTLE_DELAY_MS,
                    pollMs = WAIT_POLL_FAST_MS
                ) { !ConsentWallHandler.isAdScreenNow(service) }
            }
            // D1/R2-2: intent-шаг обязан ПОДТВЕРДИТЬ целевой экран пакетом-владельцем и
            // маркерами (браузер открывал домашнюю ленту; карусель «подтверждалась» на
            // чужом экране Настроек). Не подтвердилось после одного relaunch — маршрут
            // отдаёт false: тумблер на чужом экране не ищем, шаг идёт авто-навигацией.
            if (item.intent != null && !confirmRouteIntentScreen(step, item)) return false
            // P5: тап-шаг подсказки тоже обязан подтвердить экран, если маркеры заданы:
            // «Настройки» Проводника тапнулись, экран не открылся, и следующий уровень
            // маршрута искали на главном экране (прогон rmuyfjtvk, filemanager).
            // Не подтвердилось — один повтор тапа; иначе маршрут отдаёт false и шаг
            // уходит в авто-навигацию (подсказка, а не замена навигации).
            if (item.intent == null && item.confirmMarkers.isNotEmpty()) {
                if (!awaitRouteScreen(step, item)) {
                    AppLog.w(
                        TAG,
                        "route ${step.id}: ${index + 1}/${route.size} '$what' screen unconfirmed — retry tap"
                    )
                    StepDiagnostics.note(
                        step.id, "ROUTE", "tap_screen_unconfirmed step=${index + 1}"
                    )
                    // Тап мог быть проглочен всплывшим промо (прогон rmuyl4opt: диалог
                    // обновления GetApps встал ровно на тап вкладки) — закрываем стену ДО
                    // повторного тапа, иначе второй тап снова уходит в пустоту.
                    handleConsentWalls(step)
                    val retapped = when {
                        item.tapText != null -> tapRouteNode(step, text = item.tapText)
                        item.tapDesc != null -> tapRouteNode(step, desc = item.tapDesc)
                        item.tapId != null -> tapRouteNode(step, id = item.tapId, idIndex = item.tapIdIndex)
                        item.tapTopRightBlank -> tapRouteNode(step, topRightBlank = true)
                        else -> false
                    }
                    if (!retapped || !awaitRouteScreen(step, item)) {
                        AppLog.w(
                            TAG,
                            "route ${step.id}: ${index + 1}/${route.size} '$what' — fallback to auto-nav"
                        )
                        StepDiagnostics.note(
                            step.id, "ROUTE", "tap_screen_unconfirmed_final step=${index + 1}"
                        )
                        return false
                    }
                }
            }
        }
        return true
    }

    /**
     * Подтверждение экрана после intent-шага маршрута (D1/R2-2): маркеры из каталога
     * (`confirmMarkers`, иначе маркеры шага) И, если задан, `confirmPackage` — пакет
     * окна. Пакет проверяется ВМЕСТЕ с маркерами в одном поллинге: после интента окно
     * меняется не мгновенно, разовая проверка давала ложный провал на живом устройстве.
     * Пустые наборы подтверждения не требуют.
     */
    internal suspend fun awaitRouteScreen(
        step: SimpleSteps.Step,
        item: SemanticCatalog.RouteItem,
        timeoutMs: Long = ROUTE_SCREEN_WAIT_MS
    ): Boolean {
        // Пакет-владелец задан, а маркеров у шага маршрута нет (маршрут §76: intent → домашний
        // экран): подтверждаем ПАКЕТОМ, без подстановки маркеров ЦЕЛИ шага — иначе домашний
        // экран магазина «не подтверждался» маркерами «Конфиденциальность» и маршрут умирал
        // (прогоны rmuybnsfu/rmuyfjtvk, getapps). Маркеры цели подставляем только когда пакет
        // не задан — прежнее поведение шагов без явного владельца экрана.
        val markers = item.confirmMarkers.ifEmpty {
            if (item.confirmPackage.isNotEmpty()) emptyList() else SemanticCatalog.screenMarkers(step.id)
        }
        val packages = item.confirmPackage
        val readyIds = SemanticCatalog.entryReadyIds(step.id)
        if (markers.isEmpty() && packages.isEmpty()) return true
        // Опрос с ранним выходом: как только экран маршрута опознан — идём дальше.
        val hit = waitFor(
            stepId = step.id,
            reason = WAIT_ROUTE_CONFIRM,
            timeoutMs = timeoutMs,
            pollMs = ROUTE_SCREEN_POLL_MS
        ) { routeScreenMatches(markers, packages) || (readyIds.isNotEmpty() && screenHasId(readyIds)) }
        if (!hit) {
            // Точная причина провала подтверждения: пакет окна и подпись экрана — иначе
            // разбор следующего прогона снова упирается в догадки (sys_recommendations,
            // прогон rmux0jpyi: экран AppManager виден, а подтверждение не проходит).
            val root = service.rootInActiveWindow
            val pkg = root?.packageName?.toString().orEmpty()
            val text = ComponentVerifier.screenText(root)
            if (root != null) recycleNode(root)
            StepDiagnostics.note(
                step.id, "ROUTE",
                "confirm_miss pkg=" + pkg + " want=" + packages + " markers=" + markers +
                    " screen='" + text.take(90) + "'"
            )
        }
        return hit
    }

    /**
     * Узел маршрута (текст/описание) присутствует на текущем экране: условие раннего
     * выхода ожидания повторного тапа (drawer/список MIUI анимируется).
     */
    private fun routeNodePresent(item: SemanticCatalog.RouteItem): Boolean {
        val texts = listOfNotNull(item.tapText, item.tapDesc)
        if (texts.isEmpty()) return false
        val root = service.rootInActiveWindow ?: return false
        val node = findClickableByText(root, texts)
        recycleNode(node)
        recycleNode(root)
        return node != null
    }

    /**
     * Экран маршрута опознан: пакет окна ∈ `confirmPackage` (если задан) И маркеры
     * (если заданы). Отдельный от [awaitRouteScreen] шаг нужен, чтобы оба условия
     * читались из ОДНОГО снимка окна.
     */
    private fun routeScreenMatches(markers: List<String>, packages: List<String>): Boolean {
        val root = service.rootInActiveWindow ?: return false
        val text = collectAllText(root)
        val fg = root.packageName?.toString()
        recycleNode(root)
        val packageOk = packages.isEmpty() ||
            packages.any { it.equals(fg, ignoreCase = true) }
        val markersOk = markers.isEmpty() ||
            markers.any { TextMatcher.normalizedContains(text, it) }
        return packageOk && markersOk
    }

    /**
     * Подтверждение экрана intent-шага маршрута с одной повторной попыткой (D1, R2-2):
     * не подтвердилось — relaunch (компонента, затем запасное действие из каталога),
     * иначе false: тумблер на чужом экране не ищем (прогон rmuojptft).
     */
    internal suspend fun confirmRouteIntentScreen(
        step: SimpleSteps.Step,
        item: SemanticCatalog.RouteItem
    ): Boolean {
        // Откат стартует с экрана, оставленного предыдущим шагом (5 из 6 `confirm_miss`):
        // первому пункту маршрута даём ПОЛНОЕ окно подтверждения, а не короткий `waitMs`
        // пункта — иначе окно проваливается раньше, чем MIUI вернёт приложение на нужный
        // экран. Форвард не трогаем: короткое окно проверено прогонами (решение 1.1-A1).
        if (reverseCtx != null && awaitRouteScreen(step, item, ROUTE_SCREEN_RETRY_WAIT_MS)) {
            AppLog.i(TAG, "route ${step.id}: screen confirmed in reverse window")
            return true
        }
        if (awaitRouteScreen(step, item)) return true
        // Экран мог быть просто перекрыт стеной/промо (а не сбоем интента): закрываем
        // стену и даём ещё одно полное окно подтверждения БЕЗ relaunch — перезапуск
        // тратил время впустую (прогон rmuvlyyor: filemanager).
        if (handleConsentWalls(step) > 0 && awaitRouteScreen(step, item)) {
            AppLog.i(TAG, "route ${step.id}: screen confirmed after consent wall")
            return true
        }
        AppLog.w(TAG, "route ${step.id}: screen unconfirmed — relaunch")
        StepDiagnostics.note(step.id, "ROUTE", "screen_unconfirmed")
        relaunchRouteIntent(item, step.launchPackage)
        if (awaitRouteScreen(step, item, ROUTE_SCREEN_RETRY_WAIT_MS)) {
            AppLog.i(TAG, "route ${step.id}: screen confirmed after relaunch")
            return true
        }
        AppLog.w(
            TAG,
            "route ${step.id}: screen unconfirmed after relaunch — fallback to auto-nav " +
                "without touching a foreign screen"
        )
        StepDiagnostics.note(step.id, "ROUTE", "screen_unconfirmed after_relaunch")
        return false
    }

    /**
     * Один relaunch intent-шага: сначала та же компонента, затем запасное действие
     * (`RouteItem.fallbackIntent`, вердикт probe OK). Оба исхода логируются.
     */
    private fun relaunchRouteIntent(item: SemanticCatalog.RouteItem, pkg: String?): Boolean {
        val byComponent = item.intent?.let { startRouteIntent(it, clearTask = true, pkg = pkg) } == true
        val action = item.fallbackIntent
        val byAction = action?.let { startRouteIntent(it, clearTask = true, pkg = pkg) } == true
        AppLog.i(
            TAG,
            "route relaunch: component='${item.intent}' ok=$byComponent " +
                "action='$action' ok=$byAction"
        )
        val relaunched = byComponent || byAction
        // Отчёт отката различает «вернул сразу» и «вернул после повторного запуска».
        if (relaunched) reverseCtx?.relaunchUsed = true
        return relaunched
    }

    /**
     * Доп. цели варианта, обязанные отработать ДО главного тумблера (карусель: строки
     * подменю пропадают вместе с главным тумблером). Раньше блок жил только в
     * drill-ветке, а шаги с RouteScript уходили в [executeRouteScript] и возвращались
     * сразу в [findAndToggleSwitch] — доп. цели не выполнялись вовсе (прогон rmuod5cmm:
     * карусель выключила 1 тумблер из 5 и отчиталась OK).
     */
    private suspend fun runPreMainExtras(step: SimpleSteps.Step) {
        // Откат снимает изменения в обратном порядке применения; фазы те же (зависимые строки
        // возвращаем, пока они видны — главный тумблер ещё не тронут).
        val preTargets = ReverseExtras.orderFor(
            SemanticCatalog.extraTargetsBeforeMain(step.id),
            reverseCtx != null
        )
        if (preTargets.isEmpty()) return
        val markers = SemanticCatalog.screenMarkers(step.id)
        // Экран читаем ЗДЕСЬ (живой), а не из снимка до route: на входе в шаг активным
        // было окно прошлого шага (прогон rmuod5cmm: PERCEPTION pkg=com.google.android.gms).
        val liveRoot = service.rootInActiveWindow
        val livePackage = liveRoot?.packageName?.toString()
        recycleNode(liveRoot)
        // Пакет окна обязан быть «своим» для шага: маркеры без проверки пакета ложно
        // подтверждали экран (прогон rmv6x9ts1, carousel: markers_ok=true на странице
        // «Блокировка экрана», где «Карусель обоев» — строка-ссылка, а не тумблер).
        val packageOk = extraTargetsPackageOk(livePackage)
        val liveScreen = currentScreenText()
        val markersOk = markers.isEmpty() ||
            markers.any { TextMatcher.normalizedContains(liveScreen, it) }
        StepDiagnostics.note(
            step.id, "EXTRA",
            "pre_targets=${preTargets.size} markers_ok=$markersOk package_ok=$packageOk"
        )
        if (!packageOk || !markersOk) {
            AppLog.w(
                TAG,
                "extra targets skipped: screen not confirmed step=${step.id} " +
                    "package_ok=$packageOk markers_ok=$markersOk"
            )
            return
        }
        runExtraTargets(step, preTargets)
    }

    /**
     * Интент сценария: `pkg/Class` (явная компонента), `scheme://authority` (deep-link
     * приложения, напр. `mimarket://settings` — проба OK: экран настроек GetApps без вкладки
     * и шестерёнки) либо action.
     *
     * URI-ветке [Intent.FLAG_ACTIVITY_NEW_TASK] ставится сразу здесь: deep-link стартует из
     * фонового сервиса, без флага система отказала бы в старте. internal — для тестов.
     */
    internal fun parseRouteIntent(spec: String, pkg: String?): Intent = when {
        spec.contains("://") -> {
            Intent(Intent.ACTION_VIEW, android.net.Uri.parse(spec)).apply {
                if (!pkg.isNullOrBlank()) setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        spec.contains('/') -> {
            val p = spec.substringBefore('/')
            val cls = spec.substringAfter('/').let { if (it.startsWith(".")) p + it else it }
            Intent().setComponent(android.content.ComponentName(p, cls))
        }
        else -> Intent(spec)
    }

    /**
     * Интент сценария: `pkg/Class` (явная компонента), `scheme://authority` (deep-link
     * приложения) либо action.
     *
     * [clearTop] добавляет `FLAG_ACTIVITY_CLEAR_TOP` — нужно, когда приложение шага
     * уже открыто на вложенном экране: запуск корневой `TabSettingActivity` с
     * `NEW_TASK` лишь выводит задачу поверх, и наверху остаётся прежний экран
     * (`CardSettingsActivity`) — подтверждение маркеров не проходит, `appvault_about`
     * уходил `not_applicable` (прогон rmusp726z). CLEAR_TOP закрывает экраны над целью.
     */
    private fun startRouteIntent(
        spec: String,
        clearTop: Boolean = false,
        clearTask: Boolean = false,
        pkg: String? = null
    ): Boolean = try {
        val intent = parseRouteIntent(spec, pkg)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (clearTop) intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
        // CLEAR_TASK — только для relaunch route-интента (сброс промо-мастера свежего
        // приложения), не для интентов шага: состояние приложения между шагами не теряем.
        if (clearTask) intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
        service.startActivity(intent)
        true
    } catch (e: Exception) {
        AppLog.w(TAG, "route intent failed: '$spec' — ${e.message}")
        false
    }

    /**
     * Целевой пакет route-интента уже на переднем плане: запуск с `NEW_TASK`
     * только выведет его задачу поверх, нужная activity не поднимется — поэтому
     * для такого случая маршрут запускается с `CLEAR_TOP`.
     *
     * spec — `pkg/Class`, голый пакет (deep-link маршрут: пакет даёт `confirmPackage`)
     * либо сырой URI. Строку-URI отсекаем по `':'` (`fashiongallery://home` →
     * `substringBefore('/')` дал бы `fashiongallery:`, а не пакет): фильтр по ФОРМЕ строки,
     * пакет из схемы не выводится.
     */
    private fun isTargetAppForeground(spec: String): Boolean {
        val pkg = if (spec.contains('/')) spec.substringBefore('/') else spec
        if (pkg.isEmpty() || pkg.contains(':')) return false
        val root = service.rootInActiveWindow ?: return false
        val fg = root.packageName?.toString()
        recycleNode(root)
        return pkg == fg
    }

    /**
     * Тап узла сценария по тексту, описанию или суффиксу resource-id. Узел может быть
     * ниже сгиба («Использование и диагностика» в Конфиденциальности) — до 3 попыток
     * с прокруткой.
     */
    internal suspend fun tapRouteNode(
        step: SimpleSteps.Step,
        text: String? = null,
        desc: String? = null,
        id: String? = null,
        /** Индекс среди узлов с тем же id (нижние вкладки без подписей: `id=tab` ×4). */
        idIndex: Int? = null,
        /** Номер пункта маршрута (1-based) — для диагностики провала. */
        routeIndex: Int? = null,
        /** Тап по самой правой кликабельной иконке заголовка без текста и описания:
         * шестерёнка настроек Mi Apps в дереве WebView не имеет ни текста, ни id
         * (дамп diagnostic_snapshot_getapps_*.json, прогон rmuwvcqiw). */
        topRightBlank: Boolean = false
    ): Boolean {
        // Счётчики для диагностики провала пункта (3.2 разбора rmv8b85e7): «узла не было
        // в дереве» и «узел был, но кликабельной цели нет» — разные причины.
        var seen = 0
        var clickableSeen = 0
        var stoppedScrolling = false
        for (attempt in 0 until 3) {
            // Стена/промо могут появиться ПОСЛЕ старта пункта: закрываем и пробуем снова —
            // образец topRightBlank. Гипотеза «промо карусели всплывает через ~1 с после
            // deep-link» логом НЕ подтверждена (в окне прогона rmv8b85e7 строк consent нет);
            // наблюдаемый механизм провала пункта — слепая прокрутка. Ретрай безвреден, но
            // приёмке его как причину успеха приписывать нельзя.
            if (attempt == 1 && handleConsentWalls(step) > 0) {
                AppLog.i(TAG, "route ${step.id}: tap node — consent wall handled, retry")
            }
            val root = service.rootInActiveWindow ?: return false
            if (topRightBlank) {
                recycleNode(root)
                // Шапка WebView рисуется не мгновенно (прогон rmux1uiii: через 1.5 с после
                // тапа вкладки иконок ещё не было) — ждём появления самой правой пустой
                // кликабельной иконки заголовка опросом, а не одним снимком.
                // Бюджет: одна полная попытка + одна короткая после закрытия промо-стены.
                // Прежние 3 попытки с прокрутками съедали ~12 с и валили шаг в timeout без
                // единой строки в логе (прогон rmuyl4opt: getapps, экран был чужой — главная).
                var icon = awaitBlankHeaderIcon(step, ROUTE_ENTRY_READY_WAIT_MS)
                if (icon == null && handleConsentWalls(step) > 0) {
                    AppLog.i(TAG, "route ${step.id}: blank header icon — retry after consent wall")
                    icon = awaitBlankHeaderIcon(step, ROUTE_TAP_RETRY_WAIT_MS * 3)
                }
                if (icon == null) {
                    // Честный провал пункта маршрута вместо молчаливого выгорания бюджета:
                    // пункт не найден — вызывающий уходит в авто-навигацию.
                    AppLog.w(
                        TAG,
                        "route ${step.id}: top_right_blank not_found — fallback to auto-nav"
                    )
                    StepDiagnostics.note(step.id, "ROUTE", "top_right_blank not_found")
                    return false
                }
                val rect = Rect().also { icon.getBoundsInScreen(it) }
                val before = currentScreenText()
                val tapped = tapNode(icon)
                recycleNode(icon)
                if (!tapped) return false
                // WebView-иконка принимает ACTION_CLICK, но перехода не делает:
                // экран не сменился — повторяем тап ЖЕСТОМ по центру тех же bounds
                // (скриншот прогона rmux0jpyi: профиль GetApps остался на месте).
                val changed = waitFor(
                    stepId = step.id,
                    reason = WAIT_UI_SETTLE,
                    timeoutMs = ROUTE_TAP_RETRY_WAIT_MS * 2,
                    pollMs = WAIT_POLL_FAST_MS
                ) { currentScreenText() != before }
                if (changed) return true
                val viaGesture = withOverlayPassthrough {
                    tapAtRaw(rect.centerX(), rect.centerY())
                }
                AppLog.i(TAG, "route ${step.id}: blank icon gesture retry=$viaGesture")
                return viaGesture
            }
            val labelMatch: (AccessibilityNodeInfo) -> Boolean = { node ->
                val matches = when {
                    text != null -> TextMatcher.normalizedContains(node.text?.toString(), text)
                    desc != null ->
                        TextMatcher.normalizedContains(node.contentDescription?.toString(), desc)
                    id != null -> node.viewIdResourceName?.endsWith(id) == true
                    else -> false
                }
                // Кнопки установки/обновления/скачивания маршрут не нажимает никогда
                // (инцидент 06.10.2026: тап по «СКАЧАТЬ» магазина запустил пачку установок).
                val label = node.text?.toString() ?: node.contentDescription?.toString()
                matches && !isInstallBlockedLabel(label)
            }
            val allMatches = NodeTree.findAllInTree(root, predicate = labelMatch)
            seen = allMatches.size
            val nodes = allMatches.filter { clickableAncestorOrSelf(it) != null }
            allMatches.forEach { if (it !in nodes) recycleNode(it) }
            clickableSeen = nodes.size
            // Позиционный выбор (вкладки MIUI без подписи): берём N-й совпавший узел,
            // а не первый — иначе «Профиль» подменялся бы «Главной».
            val indexed = if (idIndex != null && id != null) {
                nodes.getOrNull(idIndex)?.let { chosen ->
                    nodes.forEach { if (it !== chosen) recycleNode(it) }
                    listOf(chosen)
                } ?: emptyList()
            } else {
                nodes
            }
            val node = indexed.firstOrNull { n ->
                // Точное совпадение приоритетнее вхождения: «Настройки» не должно
                // матчить «Сбросить настройки приложений» (иначе маршрут жмёт соседний
                // пункт меню — прогон rmuk3w8a5, шаг sys_recommendations).
                val label = when {
                    text != null -> n.text?.toString()
                    desc != null -> n.contentDescription?.toString()
                    else -> null
                }.orEmpty()
                val query = text ?: desc ?: id ?: ""
                TextMatcher.normalizedContains(label, query) &&
                    TextMatcher.normalizedContains(query, label)
            } ?: indexed.firstOrNull()
            if (node != null) {
                indexed.forEach { if (it !== node) recycleNode(it) }
                val target = clickableAncestorOrSelf(node) ?: node
                val tapped = tapNode(target)
                if (target !== node) recycleNode(target)
                recycleNode(node)
                recycleNode(root)
                return tapped
            }
            recycleNode(root)
            if (attempt >= 2) break
            // Слепая прокрутка запрещена: на контентных экранах (предпросмотр карусели) свайп
            // листает содержимое, а не список — прогон rmv8b85e7: два `scroll: container down`
            // вместо тапа по шестерёнке, и confirm_miss показал уже контент карусели.
            // Крутим только если прокрутка ФАКТИЧЕСКИ меняет текст экрана (это список).
            if (!scrollDownVerified()) {
                AppLog.i(TAG, "route ${step.id}: scroll did not move the screen — stop scrolling")
                stoppedScrolling = true
                break
            }
        }
        if (!topRightBlank) {
            // Диагностика провала пункта: приёмка 3.2 требует строку целиком, иначе
            // «узла не было» и «узел был без кликабельной цели» неразличимы в логе.
            val fgRoot = service.rootInActiveWindow
            val fg = fgRoot?.packageName?.toString() ?: "-"
            val rootOk = fgRoot != null
            recycleNode(fgRoot)
            StepDiagnostics.note(
                step.id, "ROUTE",
                "taps_miss step=${routeIndex ?: "-"} id='${id.orEmpty()}' text='${text.orEmpty()}' " +
                    "desc='${desc.orEmpty()}' fg=$fg windows=${windowPackages()} root=$rootOk " +
                    "idSeen=$seen clickableSeen=$clickableSeen scrolled=${!stoppedScrolling}"
            )
        }
        // Узел с подписью есть, но кликабельного предка у него нет (страницы WebView:
        // мастер магазина — «Пропустить»): тапаем по центру самой подписи, иначе
        // маршрут считался бы непройденным при видимой кнопке. Для позиционного
        // выбора (idIndex) этот путь не применяется — там подписи нет.
        val byLabel = if (idIndex == null) listOfNotNull(text, desc) else emptyList()
        if (byLabel.isNotEmpty() && tapLabelCenterByTexts(byLabel, emptyList())) return true
        return false
    }

    /**
     * Лента виджетов (App Vault) на экране: её карточки приходят из
     * `com.mi.android.globalminusscreen`, хотя окно принадлежит лаунчеру — поэтому
     * признак ищется по resource-id в дереве, а не по активному пакету.
     */
    private fun isAppVaultVisible(ids: List<String> = APP_VAULT_ID_HINTS): Boolean {
        val root = service.rootInActiveWindow ?: return false
        val nodes = NodeTree.findAllInTree(root, predicate = { node ->
            val id = node.viewIdResourceName
            id != null && ids.any { id.contains(it) }
        })
        val found = nodes.isNotEmpty()
        nodes.forEach { recycleNode(it) }
        recycleNode(root)
        return found
    }

    private suspend fun swipeUp() {
        val screen = displayBounds()
        performGesture(
            screen.width() / 2f,
            screen.height() * 0.8f,
            screen.width() / 2f,
            screen.height() * 0.2f,
            300
        )
    }

    /** Поиск тумблера вынесен в [SwitchFinder] (3 прохода + нечёткий рубеж). */
    private fun findSwitchByText(
        root: AccessibilityNodeInfo?,
        texts: List<String>
    ): AccessibilityNodeInfo? = SwitchFinder.findSwitch(root, texts)

    /**
     * Поиск тумблера строки с прокруткой: строка может стоять на самой кромке экрана
     * (Проводник «Безопасность» → «Персонализация услуг»: Switch `[0,1995][1080,2179]`
     * при экране 2179 — подпись вообще не попадала в дерево, и цель объявлялась
     * выполненной, хотя тумблер остался включённым; прогон rmuod5cmm).
     */
    internal suspend fun findSwitchByTextWithScroll(
        texts: List<String>,
        attempts: Int = SWITCH_FALLBACK_SCROLLS,
        logLabel: String? = null
    ): AccessibilityNodeInfo? {
        var stalled = 0
        for (attempt in 0 until attempts) {
            val root = service.rootInActiveWindow ?: return null
            val found = findSwitchByText(root, texts)
            recycleNode(root)
            if (found != null) return found
            if (logLabel != null) {
                AppLog.i(TAG, "switch: scroll attempt ${attempt + 1}/$attempts for '$logLabel'")
            }
            val changed = scrollDownVerified()
            stalled = if (changed) 0 else stalled + 1
            if (stalled >= ROW_SCROLL_STALL_LIMIT) return null
        }
        return null
    }

    /**
     * Главный тумблер шага уже выключен. Нужен, чтобы отличить законное исчезновение
     * зависимой строки (карусель: строки подменю пропадают вместе с главным тумблером)
     * от промаха автоматизации, когда строка на устройстве есть, но не найдена.
     */
    private fun mainSwitchIsOff(step: SimpleSteps.Step): Boolean {
        val root = service.rootInActiveWindow ?: return false
        val node = findSwitchByText(root, searchTextsFor(step))
        val state = node?.let { SwitchFinder.isChecked(it) }
        recycleNode(node); recycleNode(root)
        return state == false
    }

    private fun isSwitchLike(node: AccessibilityNodeInfo): Boolean =
        SwitchFinder.isSwitchLike(node)

    /** Обход дерева вынесен в [NodeTree]. */
    private fun findInTree(
        root: AccessibilityNodeInfo,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? = NodeTree.findInTree(root, predicate)

    /** Поиск тумблера рядом с подписью вынесен в [SwitchFinder]. */
    private fun findSwitchNear(node: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        SwitchFinder.findSwitchNear(node)

    /** Нормализованное сравнение текста/описания узла вынесено в [NodeTree]. */
    private fun matchesAny(
        node: AccessibilityNodeInfo,
        texts: List<String>,
        fuzzy: Boolean = false
    ): Boolean = NodeTree.matchesAny(node, texts, fuzzy)

    /** Ближайший кликабельный узел вынесен в [NodeTree]. */
    private fun clickableAncestorOrSelf(node: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        NodeTree.clickableAncestorOrSelf(node)

    /** Кликабельный узел, чьи text/contentDescription ТОЧНО равны одной из подписей уровня. */
    private fun findExactClickableByText(
        root: AccessibilityNodeInfo,
        texts: List<String>
    ): AccessibilityNodeInfo? {
        val matches = mutableListOf<AccessibilityNodeInfo>()
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 20) return
            val text = node.text?.toString()
            val desc = node.contentDescription?.toString()
            val hit = texts.any { t ->
                t.isNotBlank() &&
                    (TextMatcher.normalizedEquals(text, t) || TextMatcher.normalizedEquals(desc, t))
            }
            if (hit && !isForbiddenTapTarget(node)) {
                clickableAncestorOrSelf(node)?.let { target ->
                    if (!isForbiddenTapTarget(target)) matches.add(target)
                }
            }
            for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1)
        }
        walk(root, 0)
        return pickBestDrillCandidate(matches)
    }

    /**
     * Выбор цели drill из нескольких совпадений: помеченный контрол (Button/ImageView/
     * ImageButton с подписью или описанием) важнее безымянного кликабельного контейнера.
     * Прогон rmvimewq4 (`security_sys`): drill тапнул безымянную карточку `FrameLayout`,
     * хотя на экране была кнопка ⚙ `id=settings` — шаг ушёл на другой экран приложения.
     */
    private fun pickBestDrillCandidate(
        candidates: List<AccessibilityNodeInfo>
    ): AccessibilityNodeInfo? = candidates.maxByOrNull { node ->
        val cls = node.className?.toString().orEmpty()
        val labelled = !node.text?.toString().isNullOrBlank() ||
            !node.contentDescription?.toString().isNullOrBlank()
        val controlClass = cls.contains("Button") || cls.contains("ImageView")
        (if (controlClass) 2 else 0) + (if (labelled) 1 else 0) + (if (node.isClickable) 1 else 0)
    }

    internal fun findClickableByText(
        root: AccessibilityNodeInfo? = service.rootInActiveWindow,
        texts: List<String>
    ): AccessibilityNodeInfo? {
        root ?: return null
        findClickableInTree(root, texts)?.let { return it }
        // Меню/поповер MIUI — отдельное окно: пункт «О приложении» в активном корне
        // отсутствует (прогон 23–24.10, shareme drill_failed, recon shareme_more.xml).
        for (popup in popupRoots(root.packageName?.toString())) {
            val hit = findClickableInTree(popup, texts)
            recycleNode(popup)
            if (hit != null) return hit
        }
        return null
    }

    /** Кликабельная подпись в дереве одного окна. */
    private fun findClickableInTree(
        root: AccessibilityNodeInfo,
        texts: List<String>
    ): AccessibilityNodeInfo? {
        val matches = mutableListOf<AccessibilityNodeInfo>()
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 20) return
            if (matchesAny(node, texts) && !isForbiddenTapTarget(node)) {
                clickableAncestorOrSelf(node)?.let { target ->
                    if (!isForbiddenTapTarget(target)) matches.add(target)
                }
            }
            for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1)
        }
        walk(root, 0)
        return pickBestDrillCandidate(matches)
    }

    // internal — для тестируемости (SimpleRunnerScrollTest: строка ниже сгиба).
    internal suspend fun findClickableByTextWithScroll(
        texts: List<String>,
        attempts: Int = SWITCH_FALLBACK_SCROLLS,
        logLabel: String? = null,
        abort: (() -> Boolean)? = null
    ): AccessibilityNodeInfo? {
        var stalled = 0
        for (attempt in 0 until attempts) {
            findClickableByText(texts = texts)?.let { return it }
            // Экран с видимой целью шага не прокручиваем: поиск уровня уже бессмыслен,
            // а прокрутка уводит целевую строку за сгиб (прогон rmuybnsfu, carousel).
            if (abort?.invoke() == true) {
                if (logLabel != null) {
                    AppLog.i(TAG, "drill: scroll search aborted, target screen is open ('$logLabel')")
                }
                return null
            }
            val root = service.rootInActiveWindow ?: return null
            recycleNode(root)
            if (logLabel != null) {
                AppLog.i(TAG, "drill: scroll attempt ${attempt + 1}/$attempts for '$logLabel'")
            }
            val changed = scrollDownVerified()
            stalled = if (changed) 0 else stalled + 1
            if (stalled >= ROW_SCROLL_STALL_LIMIT) {
                // Экран не двигается (поповер/ViewPager/жест не дошёл): дальнейшие
                // прокрутки бесполезны — выходим сразу, а не «до конца попыток».
                AppLog.w(TAG, "drill: scroll stalled for '$logLabel'")
                break
            }
        }
        return findClickableByText(texts = texts)
    }

    /**
     * Первый прокручиваемый контейнер ПОД окном. Прежняя версия поднималась вверх
     * по `parent` и всегда возвращала null (у окна нет scrollable-предка): drill и
     * поиск тумблеров не прокручивали экран вовсе — «Приложения» на корне Настроек
     * и тумблеры ниже сгиба не находились (прогон rmu8lzcu9).
     */
    internal fun findScrollableContainer(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val containers = NodeTree.findAllInTree(root, predicate = { it.isScrollable })
        if (containers.isEmpty()) return null
        // Предпочитаем вертикальный контейнер (основной список), а не строку вкладок:
        // на экране Тем первым в дереве идёт горизонтальный таб-стрип, и прокрутка
        // уходила в него (прогон rmu8qhjhi).
        val vertical = containers.firstOrNull { c ->
            val r = Rect().also { c.getBoundsInScreen(it) }
            r.height() > r.width()
        }
        return vertical ?: containers.first()
    }

    /** Есть ли на экране прокручиваемый контейнер (список настроек, а не поповер). */
    private fun hasScrollableScreen(): Boolean {
        val root = service.rootInActiveWindow ?: return false
        val container = findScrollableContainer(root)
        recycleNode(container)
        recycleNode(root)
        return container != null
    }

    /**
     * Прокрутка вправо горизонтального контейнера: вкладка цели может быть за правым
     * краем (Темы: вкладка «Профиль» — прогон rmu8qhjhi). Вертикальные контейнеры
     * не трогаются.
     */
    private suspend fun scrollRightOnce(): Boolean {
        val root = service.rootInActiveWindow ?: return false
        val containers = NodeTree.findAllInTree(root, predicate = { it.isScrollable })
        val horizontal = containers.firstOrNull { c ->
            val r = Rect().also { c.getBoundsInScreen(it) }
            r.width() > r.height() * 2
        }
        val scrolled = horizontal?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true
        containers.forEach { recycleNode(it) }
        recycleNode(root)
        if (scrolled) {
            AppLog.i(TAG, "scroll: container right")
            delay(SCROLL_SETTLE_WAIT_MS)
        }
        return scrolled
    }

    /**
     * Прокрутка экрана вниз. Контейнер прокручивается action'ом, а если его нет —
     * жестом: списки MIUI бывают без ScrollView-предка, доступного accessibility.
     */
    /** Пакеты всех окон — для диагностики провала пункта маршрута. */
    private fun windowPackages(): String = runCatching {
        val names = ArrayList<String>()
        service.windows.forEach { window ->
            val root = window.root
            names.add(root?.packageName?.toString() ?: "?")
            recycleNode(root)
        }
        names.joinToString(",")
    }.getOrDefault("n/a")

    private suspend fun scrollDownOnce() {
        val root = service.rootInActiveWindow ?: return
        val scrollable = findScrollableContainer(root)
        val byContainer = scrollable?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true
        recycleNode(scrollable); recycleNode(root)
        if (!byContainer) swipeUp()
        AppLog.i(TAG, "scroll: ${if (byContainer) "container" else "gesture"} down")
        // Settle анимации прокрутки: фактический сдвиг проверяет вызывающий
        // ([scrollDownVerified] — по подписи экрана), дублировать опрос не нужно.
        delay(SCROLL_SETTLE_WAIT_MS)
    }

    /**
     * Прокрутка с проверкой эффекта: контейнер списка может ответить `false`
     * (Cleaner/App Vault: `scroll: gesture down` четыре раза подряд, экран не
     * сдвинулся — шаг не нашёл строку ниже сгиба, прогон rmulhb4yq), а инъекция
     * может уйти в никуда. Возвращает true, если текст экрана фактически изменился.
     */
    private suspend fun scrollDownVerified(): Boolean {
        val before = currentScreenText()
        scrollDownOnce()
        val after = currentScreenText()
        return before.isNotBlank() && after.isNotBlank() && after != before
    }

    /**
     * Прокрутка вниз до появления любой из строк [texts]: тумблер или маркер целевого
     * экрана мог оказаться ниже сгиба (Mi Music: «Показывать рекламу» в разделе
     * «Дополнительные настройки»). Возвращает true, если строка появилась на экране.
     * Прокрутка без сдвига экрана прекращает цикл: бюджет шага не жжём впустую.
     */
    private suspend fun scrollUntilScreenHasAny(texts: List<String>): Boolean {
        if (texts.isEmpty()) return false
        var stalled = 0
        for (attempt in 0 until SWITCH_FALLBACK_SCROLLS) {
            if (cancelled) return false
            val changed = scrollDownVerified()
            if (screenHasAny(texts)) return true
            stalled = if (changed) 0 else stalled + 1
            if (stalled >= ROW_SCROLL_STALL_LIMIT) {
                AppLog.w(TAG, "scroll: no effect after ${attempt + 1} attempt(s) — stop")
                return false
            }
        }
        return false
    }

    /** Ожидание экрана вынесено в [ComponentVerifier] (маркеры + нечёткий рубеж). */
    private suspend fun awaitScreen(markers: List<String>, timeoutMs: Long = 3000L): Boolean =
        ComponentVerifier.awaitScreen(
            service = service,
            markers = markers,
            timeoutMs = timeoutMs,
            minMatches = 1,
            isCancelled = { cancelled }
        )

    /** Сбор текста экрана вынесен в [NodeTree]. */
    private fun collectAllText(node: AccessibilityNodeInfo?): String = NodeTree.collectText(node)

    /**
     * Актуальный текст экрана вместе с popup-окнами того же пакета (проверка смены
     * экрана после тапа). Меню MIUI живёт отдельным окном: ShareMe «Ещё» → «О приложении»
     * в `rootInActiveWindow` не видно, уровень-меню подтверждался пустым экраном, а пункт
     * меню не находился (прогон 23–24.10: shareme drill_failed, recon shareme_more.xml).
     */
    internal fun currentScreenText(): String {
        val sb = StringBuilder()
        val root = runCatching { service.rootInActiveWindow }.getOrNull()
        if (root != null) {
            sb.append(collectAllText(root))
            recycleNode(root)
        }
        for (popup in popupRoots(root?.packageName?.toString())) {
            val part = collectAllText(popup)
            if (part.isNotBlank()) {
                if (sb.isNotEmpty()) sb.append(" ")
                sb.append(part)
            }
            recycleNode(popup)
        }
        return sb.toString()
    }

    /** Переопределяемо в тестах: корни popup-окон (Robolectric не отдаёт service.windows). */
    internal var popupRootsOverride: List<AccessibilityNodeInfo>? = null

    /**
     * Корни всплывающих окон того же пакета (меню, поповеры). Активное окно и системные
     * окна не берём: их текст не относится к экрану шага. Узлы освобождает вызывающий.
     */
    internal fun popupRoots(pkg: String?): List<AccessibilityNodeInfo> {
        popupRootsOverride?.let { return it }
        if (pkg == null) return emptyList()
        val windows = runCatching { service.windows }.getOrNull() ?: return emptyList()
        val out = ArrayList<AccessibilityNodeInfo>(2)
        for (window in windows) {
            if (runCatching { window.isActive }.getOrDefault(false)) continue
            if (runCatching { window.type }.getOrDefault(-1) != AccessibilityWindowInfo.TYPE_APPLICATION) {
                continue
            }
            val root = runCatching { window.root }.getOrNull() ?: continue
            if (root.packageName?.toString() == pkg) out.add(root) else recycleNode(root)
        }
        return out
    }

    /**
     * Текст экрана без тулбара (`action_bar*`): заголовок «Конфиденциальность» не
     * должен считаться ни уровнем маршрута, ни признаком целевого экрана.
     */
    private fun collectBodyText(node: AccessibilityNodeInfo?): String {
        node ?: return ""
        val sb = StringBuilder()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > NodeTree.DEFAULT_MAX_DEPTH) return
            if (n.viewIdResourceName?.contains("action_bar") == true) return
            n.text?.let { sb.append(it).append(' ') }
            n.contentDescription?.let { sb.append(it).append(' ') }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(node, 0)
        return sb.toString()
    }

    /**
     * Последний тап ушёл по узлу с непригодными для координат bounds: `ACTION_CLICK` всё равно
     * пробуется (он не зависит от координат), поэтому эффект обязан подтвердить вызывающий
     * (в тумблере это [awaitToggleEffect] и один координатный повтор), иначе исход честно
     * отрицательный.
     */
    internal var lastTapUnverified: Boolean = false
        private set

    internal suspend fun tapNode(
        node: AccessibilityNodeInfo,
        /**
         * Перечитывание ТОГО ЖЕ узла из свежего дерева для ожидания стабильных bounds.
         * `AccessibilityNodeInfo.refresh()` не используется: он deprecated, а bounds
         * закэшированного узла не обновляются.
         */
        reacquire: (() -> AccessibilityNodeInfo?)? = null
    ): Boolean {
        lastTapUnverified = false
        var target = node
        var fresh: AccessibilityNodeInfo? = null
        var rect = Rect().also { target.getBoundsInScreen(it) }
        // Гейт (A1): вырожденные/заэкранные bounds — сначала ждём стабильности, а не тапаем
        // вслепую. ACTION_CLICK при этом не запрещается: он не зависит от координат.
        if (tapGateDecision(rect, displayBounds(), TAP_STABLE_READS) == TapGate.DEGENERATE) {
            fresh = reacquire?.let { awaitTappableReacquire(it) }
            if (fresh != null) {
                target = fresh
                rect = Rect().also { target.getBoundsInScreen(it) }
                AppLog.i(
                    TAG,
                    "tap: bounds stabilised after reacquire " +
                        "bounds=[${rect.left},${rect.top},${rect.right},${rect.bottom}]"
                )
            } else {
                // Ждать больше нечего: пробуем ACTION_CLICK и помечаем тап неверифицированным —
                // эффект обязан подтвердить вызывающий, иначе исход честно отрицательный.
                lastTapUnverified = true
            }
        }
        fun releaseAnd(result: Boolean): Boolean {
            recycleNode(fresh)
            return result
        }
        val cls = target.className?.toString()?.substringAfterLast('.') ?: "?"
        val id = target.viewIdResourceName ?: ""
        val bounds = "[${rect.left},${rect.top},${rect.right},${rect.bottom}]"
        val mark = if (lastTapUnverified) " tap_unverified" else ""
        if (target.isClickable && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            AppLog.i(TAG, "tap: $cls id=$id clickable=true bounds=$bounds via=node$mark")
            stepMetrics.recordTap()
            return releaseAnd(true)
        }
        var parent = target.parent
        var depth = 0
        while (parent != null && depth < 5) {
            if (parent.isClickable && parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                AppLog.i(
                    TAG,
                    "tap: $cls id=$id clickable=false bounds=$bounds via=parent " +
                        "depth=${depth + 1}$mark"
                )
                stepMetrics.recordTap()
                return releaseAnd(true)
            }
            parent = parent.parent
            depth++
        }
        // ACTION_CLICK не сработал: координатный повтор ТОГО ЖЕ узла — строго внутри
        // passthrough-окна. Прежний порядок (сначала жест, окно позже) давал
        // `touch intercepted` и потерю тапа (прогон rmumuqr53).
        // Вырожденные bounds (MIUI: [559,2524][1000,2400], top>bottom) не тапаем: центр за
        // пределами дисплея, а прежний код сообщал ok=true о промахе (прогон rmvikvzqm:
        // диалог отзыва согласия остался, шаг добирал wait_miss_ms).
        if (!hasTappableBounds(rect)) {
            AppLog.w(TAG, "tap: $cls id=$id bounds=$bounds degenerate — coordinate tap skipped")
            return releaseAnd(false)
        }
        val retried = withOverlayPassthrough { tapAtRaw(rect.centerX(), rect.centerY()) }
        if (retried) {
            AppLog.i(
                TAG,
                "tap: coordinate retry inside passthrough bounds=$bounds " +
                    "id=$id center=(${rect.centerX()},${rect.centerY()})$mark"
            )
            return releaseAnd(true)
        }
        AppLog.i(
            TAG,
            "tap: $cls id=$id clickable=${target.isClickable} bounds=$bounds " +
                "via=gesture center=(${rect.centerX()},${rect.centerY()})$mark"
        )
        // Жестовая ветка — тоже тап по узлу (короткий жест 100 мс в его центре).
        val byGesture = performGesture(
            rect.centerX().toFloat(),
            rect.centerY().toFloat(),
            rect.centerX().toFloat(),
            rect.centerY().toFloat(),
            100
        )
        if (byGesture) stepMetrics.recordTap()
        return releaseAnd(byGesture)
    }

    /**
     * Ожидание пригодных bounds (A1): узел перечитывается из свежего дерева, пока его центр не
     * окажется внутри дисплея, но не дольше [TAP_STABLE_MAX_MS]. Два одинаковых вырожденных
     * чтения подряд означают «стабильно непригоден» — выходим сразу, бесконечного ожидания нет.
     *
     * @return свежий пригодный узел (освобождает вызывающий) либо null
     */
    private suspend fun awaitTappableReacquire(
        reacquire: () -> AccessibilityNodeInfo?
    ): AccessibilityNodeInfo? {
        val startedAt = System.currentTimeMillis()
        var previous: Rect? = null
        var stableReads = 0
        while (!cancelled && System.currentTimeMillis() - startedAt <= TAP_STABLE_MAX_MS) {
            val node = reacquire() ?: return null
            val rect = Rect().also { node.getBoundsInScreen(it) }
            stableReads = if (previous == rect) stableReads + 1 else 1
            previous = rect
            when (tapGateDecision(rect, displayBounds(), stableReads)) {
                TapGate.TAP_OK -> return node
                TapGate.DEGENERATE -> {
                    recycleNode(node)
                    return null
                }
                TapGate.WAIT_STABILITY -> {
                    recycleNode(node)
                    delay(TAP_STABLE_POLL_MS)
                }
            }
        }
        return null
    }

    /**
     * Позиционный тап (правый верхний угол) разрешён только когда на экране НЕТ диалога:
     * у PrivacyGrantDialog Загрузок dim-фон кликабелен на весь экран, и такой тап гасит
     * диалог отменой вместо согласия (прогон rmvikvzqm: downloads FAIL timeout в откате,
     * шаг не восстановлен). Стену обязан принимать ConsentWallHandler.
     */
    internal fun positionalTapAllowed(root: AccessibilityNodeInfo?): Boolean =
        root != null && !ConsentWallHandler.isAlertDialog(root)

    /** Узел с подписью «выход/удаление»: drill-поиск его не выбирает (см. [EXIT_TEXTS]). */
    private fun isForbiddenTapTarget(node: AccessibilityNodeInfo): Boolean {
        val text = node.text?.toString().orEmpty()
        val desc = node.contentDescription?.toString().orEmpty()
        if (text.isBlank() && desc.isBlank()) return false
        return EXIT_TEXTS.any { token ->
            TextMatcher.normalizedContains(text, token) ||
                TextMatcher.normalizedContains(desc, token)
        }
    }

    /**
     * В правом верхнем углу (куда бьёт слепой overflow-жест) стоит узел «выход/удаление».
     * Тогда жест не выполняем: координатный тап попадёт ровно в него (прогон rmvimewq4:
     * `touch/ACTION_CLICK` по «Выход» закрывал приложение).
     */
    private fun cornerHasForbiddenTarget(root: AccessibilityNodeInfo): Boolean {
        val screen = displayBounds()
        val xMin = (screen.width() * 0.85f).toInt()
        val yMax = (screen.height() * 0.15f).toInt()
        var found = false
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (found || node == null || depth > 20) return
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0 &&
                rect.centerX() >= xMin && rect.centerY() <= yMax &&
                isForbiddenTapTarget(node)
            ) {
                found = true
                return
            }
            for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1)
        }
        walk(root, 0)
        return found
    }

    /** Переопределяемо в тестах: реальные границы дисплея (Robolectric их не отдаёт). */
    internal var displayBoundsOverride: Rect? = null

    /**
     * Полный размер дисплея с системными панелями — эталон для абсолютных координат узлов
     * и для жестов (как эталон геометрии оверлея). `resources.displayMetrics` контекста
     * сервиса системные вставки вычитает: узел у нижней кромки (mivideo `tab_mine`, центр
     * (687,2193) при дисплее 1080x2400) объявлялся вырожденным (прогон 23–24.10).
     */
    private fun displayBounds(): Rect {
        displayBoundsOverride?.let { return Rect(it) }
        val bounds = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val wm = service.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                wm?.currentWindowMetrics?.bounds
            } else {
                null
            }
        }.getOrNull()
        if (bounds != null && !bounds.isEmpty) return Rect(bounds)
        // Мок/недоступный сервис (unit-тесты, сервис без ресурсов): пустой прямоугольник
        // означает «дисплей неизвестен» — гейт тапа честно откажет координатному пути,
        // а не упадёт NPE на каждом тапе.
        val dm = runCatching { service.resources?.displayMetrics }.getOrNull() ?: return Rect()
        return Rect(0, 0, dm.widthPixels, dm.heightPixels)
    }

    /** Bounds пригодны для координатного тапа: непустые и центр в пределах реального дисплея. */
    internal fun hasTappableBounds(rect: Rect): Boolean {
        if (rect.width() <= 0 || rect.height() <= 0) return false
        val screen = displayBounds()
        return rect.centerX() in screen.left until screen.right &&
            rect.centerY() in screen.top until screen.bottom
    }

    /** Жест с временно снятым поглощением тапов оверлеем (см. [withOverlayPassthrough]). */
    private suspend fun performGesture(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long
    ): Boolean = withOverlayPassthrough(durationMs) {
        performGestureRaw(startX, startY, endX, endY, durationMs)
    }

    private suspend fun performGestureRaw(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long
    ): Boolean = suspendCancellableCoroutine { cont ->
        val path = Path().apply { moveTo(startX, startY); lineTo(endX, endY) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs)).build()
        val dispatched =
            service.dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }

                override fun onCancelled(g: GestureDescription?) {
                    if (cont.isActive) cont.resume(false)
                }
            }, null)
        if (!dispatched && cont.isActive) cont.resume(false)
    }

    /** Установлен/виден ли пакет: getPackageInfo + видимость через launcher-интент. */
    private fun isInstalled(pkg: String): Boolean = ActivityScanner.isPackageVisible(service, pkg)

    /**
     * Пакеты-кандидаты шага: семантика каталога ([SemanticCatalog.requiredPackages]) + legacy
     * `requiredPackages`. internal — чтобы ловец установщика шёл ТЕМ ЖЕ путём, что шаг: своей
     * константы у него нет, и семантическая ось не разъедется с кодом при правке каталога.
     */
    internal fun candidatePackages(step: SimpleSteps.Step): List<String> =
        (SemanticCatalog.requiredPackages(step.id) + step.requiredPackages).distinct()


    // Легаси: recycle() deprecated с API 33 (система перерабатывает узлы автоматически),
    // но на Android 10–12 возвращает узел в пул — поэтому версионный guard.
    private fun recycleNode(node: AccessibilityNodeInfo?) {
        node ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            try {
                @Suppress("DEPRECATION")
                node.recycle()
            } catch (_: Exception) {
            }
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // checked_before + гейт целостности оверлея (коммит 3: discovery/откат)
    // ══════════════════════════════════════════════════════════════

    /**
     * Хранилище снапшота отката (DataStore через приложение).
     * В unit-тестах mock-сервис не даёт Application → null, запись пропускается.
     */
    private val prefs: PreferencesManager? by lazy {
        runCatching { (service.applicationContext as? XiaoHyperApp)?.preferencesManager }
            .getOrNull()
    }

    /**
     * Ключ снапшота дополнительной цели: подпись строки, а не индекс — у одной цели
     * бывает несколько строк (карусель: «Реклама на Экране блокировки» и три подстроки
     * «Дополнительных настроек»), и откат обязан вернуть каждую свою.
     */
    internal fun extraToggleKey(stepId: String, itemText: String): String =
        "$stepId$EXTRA_KEY_MARKER$itemText"

    /** Фиксирует фактическое состояние тумблера (checked_before) в снапшоте отката.
     *  Не блокирует шаг: запись неблокирующая (in-memory зеркало + фоновый persist).
     *  Та же запись ставит признак «шаг тумблерили» для списка отката (D2): факт пишется ДО
     *  тапа, поэтому вердикт шага больше не решает, попадёт ли шаг в откат.
     *  `markToggled = false` — для доп. целей: ключ `<stepId>#extra:<подпись>` не шаг отката. */
    private fun recordCheckedBefore(
        stepId: String,
        checkedBefore: Boolean,
        markToggled: Boolean = true
    ) {
        val store = prefs ?: return
        runCatching { store.recordSimpleToggleState(stepId, checkedBefore, markToggled) }
            .onFailure { AppLog.w(TAG, "recordCheckedBefore failed: ${it.message}") }
    }

    /**
     * Гейт оверлея (Аддендум A4): ждёт до 2 с восстановления окна прогресса.
     * Не восстановилось — ставит статус «пауза» и сообщает false (шаг не выполняем).
     * В канале отката гейт выключен ([overlayGateRequired] = false): окна прогресса
     * там нет по замыслу.
     */
    // internal — для тестируемости (SimpleRunnerOverlayGateTest).
    internal suspend fun awaitOverlayReadyOrPause(): Boolean {
        if (!overlayGateRequired) return true
        if (OverlayController.isOverlaySolid()) return true
        var waited = 0L
        while (waited < OVERLAY_GATE_WAIT_MS && !OverlayController.isOverlaySolid()) {
            delay(OVERLAY_GATE_POLL_MS)
            waited += OVERLAY_GATE_POLL_MS
        }
        if (OverlayController.isOverlaySolid()) {
            AppLog.i(TAG, "overlay solid again after ${waited}ms")
            return true
        }
        AppLog.w(TAG, "overlay not solid after ${waited}ms — pausing step")
        val text = runCatching { service.getString(R.string.overlay_paused) }
            .getOrNull() ?: "overlay unavailable"
        OverlayController.updateStatus(service, text)
        return false
    }
}

/**
 * Порядок кандидатов входа: сначала интенты шага (кэш [DirectIntentNavigator], уже отфильтрованные
 * по доступности), затем launcher-интент пакета. Дубликаты снимаются по `toUri(0)`: сборщик уже
 * ставит launcher-интент первым, и добавление его хвостом не должно растягивать цепочку.
 *
 * Чистая функция: тест проверяет порядок и дедупликацию без PackageManager.
 */
internal fun entryCandidateOrder(cached: List<Intent>, launchIntent: Intent?): List<Intent> =
    (cached + listOfNotNull(launchIntent)).distinctBy { it.toUri(0) }

/**
 * Решение гейта тапа по bounds узла (A1). Тап по вырожденным/заэкранным bounds не запрещается
 * целиком: `ACTION_CLICK` диспатчится фреймворком и от координат не зависит (прогон rldmy9x8y:
 * тап по «Нет, спасибо» с центром вне дисплея закрыл диалог), поэтому сначала ждём стабильности,
 * а «узел непригоден» решает только координатный путь.
 */
internal enum class TapGate {
    /** Bounds пригодны: тап любым путём. */
    TAP_OK,

    /** Bounds непригодны, стабильность ещё не подтверждена — ждать и перечитывать дерево. */
    WAIT_STABILITY,

    /** Bounds непригодны и стабильны: ждать нечего, координатный тап запрещён. */
    DEGENERATE
}

/**
 * Гейт тапа без Android-зависимостей: bounds годны, когда они непустые и их центр внутри
 * РЕАЛЬНОГО дисплея (`displayBounds()`, а не метрики контекста сервиса — те вычитают системные
 * вставки, регрессия D12/E2 на `mivideo tab_mine`). Пустой дисплей считается непригодным.
 *
 * @param stableReads сколько чтений bounds ПОДРЯД уже совпало
 */
internal fun tapGateDecision(bounds: Rect, display: Rect, stableReads: Int): TapGate {
    if (display.isEmpty) return TapGate.DEGENERATE
    val centerInside = bounds.width() > 0 && bounds.height() > 0 &&
        bounds.centerX() in display.left until display.right &&
        bounds.centerY() in display.top until display.bottom
    if (centerInside) return TapGate.TAP_OK
    return if (stableReads >= SimpleRunner.TAP_STABLE_READS) TapGate.DEGENERATE
    else TapGate.WAIT_STABILITY
}

/**
 * Наблюдаемый эффект тапа по тумблеру (A2). Правило ОДНО для форварда и отката: эффект есть,
 * если появился диалог шага ЛИБО состояние узла стало целевым. Диалог приоритетнее: пока он на
 * экране, строка часто нечитаема, и «состояние не изменилось» ничего не доказывает.
 */
internal enum class ToggleEffect {
    /** Ни диалога, ни целевого состояния: тап не дал эффекта. */
    NONE,

    /** Узел читается и уже в целевом состоянии. */
    STATE_SETTLED,

    /** На экране диалог шага (подтверждение/отказ) — читать состояние рано. */
    DIALOG_PRESENT
}

/** Чистое правило эффекта: диалог важнее состояния, нечитаемый узел эффектом не считается. */
internal fun toggleEffectOf(
    checkedNow: Boolean?,
    target: Boolean,
    dialogVisible: Boolean
): ToggleEffect = when {
    dialogVisible -> ToggleEffect.DIALOG_PRESENT
    checkedNow != null && checkedNow == target -> ToggleEffect.STATE_SETTLED
    else -> ToggleEffect.NONE
}
