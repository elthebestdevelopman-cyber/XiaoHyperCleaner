package com.xiaohypercleaner.ui

import com.xiaohypercleaner.data.OptimizationMode
import com.xiaohypercleaner.data.PermissionSubPhase
import com.xiaohypercleaner.data.ShizukuExecutor
import com.xiaohypercleaner.data.SimpleModePhase
import com.xiaohypercleaner.data.SimpleStepState
import com.xiaohypercleaner.service.InstallerWatcherStatus

/**
 * Всё состояние главного экрана.
 * Вынесено из MainViewModel, чтобы VM оставался тонким фасадом над делегатами.
 *
 * Структура:
 * - Основные флаги (isOptimized, isWorking)
 * - Разрешения (accessibility, overlay)
 * - Диалоги (show*Dialog)
 * - Shizuku (wizard, sources, status)
 * - Simple Mode (phase, step, done)
 * - Pro Mode (final dialog, report)
 */

/**
 * Состояние скана окон (R2.1): read-only обход, тумблеры не нажимаются.
 *
 * [skippedReason] заполняется, когда обход не выполнялся: идёт фаза прогона/отката
 * ([ScreenCrawler.REASON_PHASE_RUNNING]) либо фаза началась в середине обхода
 * ([ScreenCrawler.REASON_PHASE_STARTED]). Тексты собираются в UI из строк resources.
 */
data class WindowScanStatus(
    val running: Boolean = false,
    val done: Boolean = false,
    val screens: Int = 0,
    val candidates: Int = 0,
    val skippedReason: String? = null,
    /** true — обход прерван УЖЕ НАЧАВШЕЙСЯ фазой (отдельный текст от «не начинался»). */
    val aborted: Boolean = false
)
data class MainUiState(
    // ═══════════════════════════════════════════════════════════════
    // Основные флаги
    // ═══════════════════════════════════════════════════════════════

    /** Оптимизация уже выполнена */
    val isOptimized: Boolean = false,

    /**
     * Можно ли автоматически перезагрузить устройство (только root).
     * Без root кнопка «Перезагрузить» скрыта — показываем подсказку вручную.
     */
    val canAutoReboot: Boolean = false,

    /** Сейчас выполняется оптимизация (Simple или Pro) */
    val isWorking: Boolean = false,

    /** Прогресс выполнения (0.0 - 1.0) */
    val progress: Float = 0f,

    /** Итог скана окон (R2.1). Текст собирается в UI из строк resources. */
    val windowScan: WindowScanStatus = WindowScanStatus(),

    /** Итог ловца в контексте установки: Idle — молчание, текстов не показываем. */
    val installerWatcher: InstallerWatcherStatus = InstallerWatcherStatus.Idle,

    // ═══════════════════════════════════════════════════════════════
    // Разрешения
    // ═══════════════════════════════════════════════════════════════

    /** Accessibility Service включён */
    val isAccessibilityEnabled: Boolean = false,

    /** Overlay permission предоставлено */
    val isOverlayGranted: Boolean = false,

    /** Предыдущее состояние accessibility (для определения изменений) */
    val previousAccessibility: Boolean = false,

    /** Предыдущее состояние overlay (для определения изменений) */
    val previousOverlay: Boolean = false,

    // ═══════════════════════════════════════════════════════════════
    // Диалоги разрешений
    // ═══════════════════════════════════════════════════════════════

    /** Диалог запроса Accessibility */
    val showAccessibilityDialog: Boolean = false,

    /** Сервис включён, но не подключён: диалог «не отвечает», а не запрос разрешения */
    val showAccessibilityOfflineDialog: Boolean = false,

    /** Диалог запроса Overlay */
    val showOverlayDialog: Boolean = false,

    /** Диалог Restricted Settings (Android 13+) */
    val showRestrictedDialog: Boolean = false,

    /** Диалог App Info (для разблокировки restricted) */
    val showAppInfoDialog: Boolean = false,

    /** Диалог выбора местоположения кнопки restricted */
    val showLocationDialog: Boolean = false,

    /** Fallback диалог при зависании на фазе */
    val showPermissionFallbackDialog: Boolean = false,

    /** Застрявшая фаза (для retry) */
    val stuckPhase: PermissionSubPhase? = null,

    /** Экран Restricted Settings открыт */
    val showRestrictedSettingsScreen: Boolean = false,

    /** Был ли показан экран Restricted Settings */
    val restrictedSettingsShown: Boolean = false,

    /** Диалог Battery Optimization */
    val showBatteryDialog: Boolean = false,

    /** Диалог неудачного test click */
    val showTestClickFailedDialog: Boolean = false,

    // ═══════════════════════════════════════════════════════════════
    // Попытки запроса разрешений
    // ═══════════════════════════════════════════════════════════════

    /** Количество попыток включения Accessibility */
    val accessibilityAttempts: Int = 0,

    /** Количество попыток получения Overlay */
    val overlayAttempts: Int = 0,

    /** Количество попыток открытия App Info */
    val appInfoAttempts: Int = 0,

    // ═══════════════════════════════════════════════════════════════
    // Опции оптимизации
    // ═══════════════════════════════════════════════════════════════

    /** Диалог опций (DNS filter) */
    val showOptionsDialog: Boolean = false,

    /** DNS filter включён */
    val dnsFilterEnabled: Boolean = false,

    /** Предупреждение о DNS filter */
    val showDnsWarningDialog: Boolean = false,

    /** Прозрачность уведомлений: ON — notif_* входят в план (дефолт), OFF — исключаются */
    val notifTransparency: Boolean = true,

    /** Диагностика в release переведена в FULL (7 тапов по версии в меню) */
    val diagLevelFull: Boolean = false,

    // ═══════════════════════════════════════════════════════════════
    // Выбор уровня
    // ═══════════════════════════════════════════════════════════════

    /** Диалог выбора уровня (Simple/Pro) */
    val showLevelDialog: Boolean = false,

    /** Диалог подтверждения выбора уровня */
    val showLevelConfirm: Boolean = false,

    /** Выбранный уровень */
    val selectedLevel: OptimizationMode? = null,

    /**
     * Предшаг «одной кнопки»: вопрос про рекомендации установщика после подтверждения
     * Простого режима. Спрашивается ДО старта оптимизации: окно установщика живёт только
     * во время установки, позже его уже не поймать.
     */
    val showInstallerPreStep: Boolean = false,

    /**
     * Предшаг отдан установщику: ждём переустановку. Простой режим продолжит
     * `tryResumePendingSimpleMode()` — pending-флаг выставлен после удачного открытия
     * окна установщика.
     */
    val installerPreStepWaiting: Boolean = false,

    // ═══════════════════════════════════════════════════════════════
    // Shizuku (Pro Mode)
    // ═══════════════════════════════════════════════════════════════

    /** Диалог установки Shizuku */
    val showShizukuDialog: Boolean = false,

    /** Статус Shizuku */
    val shizukuStatus: ShizukuExecutor.Status = ShizukuExecutor.Status.NOT_INSTALLED,

    /** Диалог выбора источников установки Shizuku */
    val showShizukuSources: Boolean = false,

    /** Wizard настройки Shizuku */
    val showShizukuWizard: Boolean = false,

    /** Сообщение проверки Shizuku */
    val shizukuCheckMessage: String? = null,

    /** Диалог требования Dev Mode */
    val showDevModeDialog: Boolean = false,

    // ═══════════════════════════════════════════════════════════════
    // Simple Mode
    // ═══════════════════════════════════════════════════════════════

    /** Simple Mode активен */
    val simpleModeActive: Boolean = false,

    /** Текущая фаза Simple Mode */
    val simpleModePhase: SimpleModePhase = SimpleModePhase.INACTIVE,

    /** Подфаза запроса разрешений */
    val permissionSubPhase: PermissionSubPhase = PermissionSubPhase.INACTIVE,

    /** Текущий шаг Simple Mode */
    val simpleStep: SimpleStepState? = null,

    /** Финальный результат Simple Mode (completed, total) */
    val simpleDone: Pair<Int, Int>? = null,

    // ═══════════════════════════════════════════════════════════════
    // Pro Mode результаты
    // ═══════════════════════════════════════════════════════════════

    /** Финальный диалог результатов */
    val showFinalDialog: Boolean = false,

    /** Оптимизация успешна */
    val optimizationSuccess: Boolean = false,

    /** Текст финального отчёта */
    val finalReport: String = "",

    /** Диалог запроса перезагрузки */
    val showRebootDialog: Boolean = false,

    /** Перезагрузка не удалась */
    val rebootFailed: Boolean = false,

    /** Восстановление не удалось */
    val restoreFailed: Boolean = false,

    /**
     * Шаги, которые не удалось вернуть (список из отката): показываются в диалоге
     * неполного отката, чтобы «закрыть» не было единственным выходом.
     */
    val restoreFailedSteps: List<String> = emptyList(),

    /**
     * Шаги без сохранённого значения (`UNREADABLE` в откате): их возврат невозможен, лечится
     * новым полным прогоном. Отдельный блок диалога — иначе случай «только UNREADABLE» давал
     * диалог с пустым списком и кнопкой повтора, которая таким шагам не помогает.
     */
    val restoreUnreadableSteps: List<String> = emptyList(),

    /**
     * Предлагать ли повторный откат (кнопка `btn_restore`). false — повтор не лечит
     * (единственный повод в этом случае — нечитаемые шаги), диалог даёт одну кнопку «Закрыть».
     * По умолчанию true: ветка, не прошедшая через решение (исключение в откате), обязана
     * оставить пользователю повтор.
     */
    val restoreRetryOffered: Boolean = true,

    /** Диалог уведомления о европейском регионе (EEA / GDPR) */
    val showEeaNoticeDialog: Boolean = false,
    val eeaRegionName: String = ""
) {
    // ═══════════════════════════════════════════════════════════════
    // Convenience методы
    // ═══════════════════════════════════════════════════════════════

    /** Проверяет, выполняется ли Simple Mode */
    val isSimpleModeWorking: Boolean
        get() = simpleModeActive && isWorking

    /** Проверяет, выполняется ли Pro Mode */
    val isProModeWorking: Boolean
        get() = !simpleModeActive && isWorking

    /** Проверяет, открыт ли какой-либо диалог */
    val hasOpenDialog: Boolean
        get() = showAccessibilityDialog || showAccessibilityOfflineDialog || showOverlayDialog ||
                showRestrictedDialog ||
                showAppInfoDialog || showLocationDialog || showPermissionFallbackDialog ||
                showBatteryDialog || showOptionsDialog || showDnsWarningDialog ||
                showLevelDialog || showLevelConfirm || showShizukuDialog ||
                showInstallerPreStep || installerPreStepWaiting ||
                showShizukuSources || showShizukuWizard || showDevModeDialog ||
                showFinalDialog || showRebootDialog || showEeaNoticeDialog

    /** Возвращает количество успешных шагов Simple Mode */
    val simpleCompletedCount: Int
        get() = simpleStep?.completedCount ?: simpleDone?.first ?: 0
}
