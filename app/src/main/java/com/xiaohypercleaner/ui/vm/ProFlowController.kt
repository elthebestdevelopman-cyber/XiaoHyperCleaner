package com.xiaohypercleaner.ui.vm

import android.app.Application
import android.content.Intent
import com.xiaohypercleaner.AppDependencies
import com.xiaohypercleaner.R
import com.xiaohypercleaner.XiaoHyperApp
import com.xiaohypercleaner.data.OptimizationEngine
import com.xiaohypercleaner.data.PreferencesManager
import com.xiaohypercleaner.data.RootExecutor
import com.xiaohypercleaner.data.localizedStepTitle
import com.xiaohypercleaner.service.AdbEnablerService
import com.xiaohypercleaner.service.ChainFlags
import com.xiaohypercleaner.service.OverlayController
import com.xiaohypercleaner.service.ReverseOutcome
import com.xiaohypercleaner.service.ReverseStepResult
import com.xiaohypercleaner.service.restoreIncompleteDecision
import com.xiaohypercleaner.ui.MainUiState
import com.xiaohypercleaner.util.AppLog
import com.xiaohypercleaner.util.OverlayPermissionProbe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Делегат PRO-цепочки (Shizuku/ADB): переходы разрешений, авто-редиректы,
 * запуск цепочки, откат, перезагрузка, диалоги dev-mode.
 *
 * Снимает с MainViewModel ~250 строк сложной логики управления состоянием.
 *
 * Архитектура:
 * 1. `proceedToChain()` — точка входа после выбора опций
 * 2. `handleRefresh()` — вызывается при возврате из настроек
 * 3. `advance()` — машина состояний: accessibility → overlay → start chain
 * 4. `startChain()` — запуск OptimizationEngine через AdbEnablerService
 * 5. Redirect-логика — автоматические редиректы при отказе в разрешениях
 *
 * Теги логов оставлены "MainVM", чтобы logcat-фильтры продолжали работать.
 *
 * УЛУЧШЕНИЯ:
 * 1. Явные типы для всех переменных
 * 2. Полный JavaDoc для класса, конструктора, полей и методов
 * 3. Комментарии для сложной redirect-логики
 * 4. Импортирован AppDependencies для явных типов
 *
 * @param app Application контекст
 * @param prefs PreferencesManager для работы с DataStore
 * @param getState Функция получения текущего MainUiState
 * @param update Функция обновления MainUiState (DSL-паттерн)
 * @param openAccessibilityWithHint Callback для открытия настроек Accessibility с подсказкой
 * @param openAppInfoWithHint Callback для открытия App Info с подсказкой
 * @param openAccessibilitySettings Callback для открытия настроек Accessibility
 * @param openOverlaySettings Callback для открытия настроек Overlay
 * @param scope CoroutineScope для асинхронных операций (обычно viewModelScope)
 */
class ProFlowController(
    private val app: Application,
    private val prefs: PreferencesManager,
    private val getState: () -> MainUiState,
    private val update: ((MainUiState) -> MainUiState) -> Unit,
    private val openAccessibilityWithHint: () -> Unit,
    private val openAppInfoWithHint: () -> Unit,
    private val openAccessibilitySettings: () -> Unit,
    private val openOverlaySettings: () -> Unit,
    private val scope: CoroutineScope
) {
    companion object {
        /** TAG для логирования (оставлен "MainVM" для совместимости с logcat-фильтрами) */
        private const val TAG = "MainVM"
    }

    /**
     * Тип последнего редиректа для предотвращения бесконечных циклов.
     *
     * Используется в handleRefresh() для определения, куда редиректить пользователя
     * при отказе в разрешениях:
     * - NONE — редирект не активен
     * - ACCESSIBILITY — последний редирект был в настройки Accessibility
     * - APP_INFO — последний редирект был в App Info (для разблокировки restricted)
     */
    private enum class Redirect { NONE, ACCESSIBILITY, APP_INFO }

    /** Активна ли PRO-цепочка (запущена через proceedToChain) */
    private var flowActive: Boolean = false

    /** Тип последнего редиректа (для предотвращения циклов) */
    private var lastRedirect: Redirect = Redirect.NONE

    /** Был ли уже запущен restricted flow (для loop breaker) */
    private var restrictedFlowStarted: Boolean = false

    /**
     * Точка входа в PRO-цепочку.
     * Вызывается после подтверждения опций (DNS filter).
     */
    fun proceedToChain() {
        AppLog.i(TAG, "proceedToChain")
        flowActive = true
        advance()
    }

    /**
     * PRO-ветка refreshStatuses: авто-продвижение цепочки и редиректы
     * при отказе в accessibility/overlay.
     *
     * Логика redirect (предотвращение бесконечных циклов):
     * 1. Пользователь отказал в accessibility → редирект в APP_INFO
     * 2. Пользователь вернулся из APP_INFO без результата → редирект в ACCESSIBILITY
     * 3. Пользователь снова отказал → показ restricted dialog (loop breaker)
     *
     * Возвращает управление вызывающему — Simple Mode обрабатывается ДО этого вызова.
     *
     * @param acc Текущий статус Accessibility Service
     * @param overlay Текущий статус Overlay permission
     * @param prevState Предыдущее состояние UI (для определения изменений)
     */
    fun handleRefresh(acc: Boolean, overlay: Boolean, prevState: MainUiState) {
        if (!flowActive) return

        val accessibilityJustChanged: Boolean = !prevState.previousAccessibility && acc
        val overlayJustChanged: Boolean = !prevState.previousOverlay && overlay

        when {
            // Accessibility только что включён → продолжаем цепочку
            accessibilityJustChanged -> {
                AppLog.i(TAG, "handleRefresh: accessibility just enabled, continuing chain")
                resetRedirectFlow()
                update { it.copy(accessibilityAttempts = 0) }
                advance()
            }

            // Overlay только что включён → продолжаем цепочку
            overlayJustChanged -> {
                AppLog.i(TAG, "handleRefresh: overlay just enabled, continuing chain")
                update { it.copy(overlayAttempts = 0) }
                advance()
            }

            // Пользователь отказал в accessibility после попытки → redirect логика
            !acc && prevState.accessibilityAttempts > 0 -> {
                AppLog.i(TAG, "handleRefresh: accessibility not enabled after attempt")
                when {
                    // Первый отказ → редирект в APP_INFO (для разблокировки restricted)
                    lastRedirect == Redirect.ACCESSIBILITY && !restrictedFlowStarted -> {
                        AppLog.i(TAG, "handleRefresh: denied — auto-redirect to app info")
                        restrictedFlowStarted = true
                        lastRedirect = Redirect.APP_INFO
                        openAppInfoWithHint()
                    }

                    // Вернулся из APP_INFO без результата → редирект обратно в ACCESSIBILITY
                    lastRedirect == Redirect.APP_INFO -> {
                        AppLog.i(
                            TAG,
                            "handleRefresh: back from app info — auto-redirect to accessibility"
                        )
                        lastRedirect = Redirect.ACCESSIBILITY
                        openAccessibilityWithHint()
                    }

                    // Loop breaker — пользователь уже пробовал оба пути, показываем диалог
                    else -> {
                        AppLog.i(TAG, "handleRefresh: loop breaker — showing restricted dialog")
                        update {
                            it.copy(
                                showRestrictedDialog = true,
                                showAccessibilityDialog = false,
                                showOverlayDialog = false,
                                restrictedSettingsShown = true
                            )
                        }
                    }
                }
            }

            // Пользователь отказал в overlay после попытки → показываем диалог снова
            !overlay && prevState.overlayAttempts > 0 -> {
                AppLog.i(
                    TAG,
                    "handleRefresh: overlay not enabled after attempt, showing dialog again"
                )
                update {
                    it.copy(
                        showOverlayDialog = true,
                        showAccessibilityDialog = false,
                        showRestrictedDialog = false
                    )
                }
            }

            // Нет изменений → продолжаем цепочку
            else -> advance()
        }
    }

    /**
     * Обрабатывает подтверждение диалога (accessibility или overlay).
     * Увеличивает счётчик попыток и открывает соответствующие настройки.
     */
    fun dialogAgreed() {
        val s: MainUiState = getState()

        if (s.showAccessibilityDialog) {
            update {
                it.copy(
                    showAccessibilityDialog = false,
                    showOverlayDialog = false,
                    showRestrictedDialog = false,
                    accessibilityAttempts = it.accessibilityAttempts + 1
                )
            }
            ChainFlags.waitingAccessibilityReturn = true
            lastRedirect = Redirect.ACCESSIBILITY
            openAccessibilitySettings()
        } else if (s.showOverlayDialog) {
            update {
                it.copy(
                    showAccessibilityDialog = false,
                    showOverlayDialog = false,
                    showRestrictedDialog = false,
                    overlayAttempts = it.overlayAttempts + 1
                )
            }
            openOverlaySettings()
        } else {
            update {
                it.copy(
                    showAccessibilityDialog = false,
                    showOverlayDialog = false,
                    showRestrictedDialog = false
                )
            }
        }
    }

    /**
     * Обрабатывает отмену диалога.
     * Сбрасывает flowActive и все счётчики попыток.
     */
    fun dialogCancelled() {
        flowActive = false
        resetRedirectFlow()
        update {
            it.copy(
                showAccessibilityDialog = false,
                showOverlayDialog = false,
                showRestrictedDialog = false,
                accessibilityAttempts = 0,
                overlayAttempts = 0,
                restrictedSettingsShown = false
            )
        }
    }

    /**
     * Пользователь согласился с restricted dialog.
     * Редирект в App Info для разблокировки restricted settings.
     */
    fun restrictedDialogAgreed() {
        update {
            it.copy(
                showRestrictedDialog = false,
                showAccessibilityDialog = false,
                restrictedSettingsShown = true
            )
        }
        lastRedirect = Redirect.APP_INFO
        openAppInfoWithHint()
    }

    /**
     * Пользователь отменил restricted dialog.
     * Сбрасывает flowActive и все счётчики.
     */
    fun restrictedDialogCancelled() {
        flowActive = false
        resetRedirectFlow()
        update {
            it.copy(
                showRestrictedDialog = false,
                showAccessibilityDialog = false,
                accessibilityAttempts = 0,
                restrictedSettingsShown = false
            )
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Запуск цепочки
    // ═══════════════════════════════════════════════════════════════

    /**
     * Машина состояний: проверяет разрешения и показывает нужный диалог.
     *
     * Порядок проверки:
     * 1. Accessibility → если нет, показываем диалог
     * 2. Overlay → если нет, показываем диалог
     * 3. Всё есть → запускаем цепочку
     */
    private fun advance() {
        val s: MainUiState = getState()
        AppLog.i(TAG, "advance: acc=${s.isAccessibilityEnabled}, overlay=${s.isOverlayGranted}")

        when {
            !s.isAccessibilityEnabled -> {
                AppLog.i(TAG, "advance: showing accessibility dialog")
                update {
                    it.copy(
                        showAccessibilityDialog = true,
                        showOverlayDialog = false,
                        showRestrictedDialog = false
                    )
                }
            }

            !s.isOverlayGranted -> {
                AppLog.i(TAG, "advance: showing overlay dialog")
                update {
                    it.copy(
                        showOverlayDialog = true,
                        showAccessibilityDialog = false,
                        showRestrictedDialog = false
                    )
                }
            }

            else -> {
                AppLog.i(TAG, "advance: all permissions granted, starting chain")
                flowActive = false
                resetRedirectFlow()
                update {
                    it.copy(
                        showOverlayDialog = false,
                        showAccessibilityDialog = false,
                        showRestrictedDialog = false,
                        accessibilityAttempts = 0,
                        overlayAttempts = 0,
                        restrictedSettingsShown = false
                    )
                }
                startChain()
            }
        }
    }

    /**
     * Запускает цепочку оптимизации через AdbEnablerService.
     *
     * Сохраняет pending flag в DataStore, затем:
     * - Если accessibility уже включён → запускает сервис напрямую
     * - Иначе → открывает настройки accessibility с флагом waitingAccessibilityReturn
     */
    private fun startChain() {
        val currentState: MainUiState = getState()
        AppLog.i(
            TAG,
            "startChain: setting pending flag, dnsFilter=${currentState.dnsFilterEnabled}"
        )

        scope.launch {
            prefs.setPendingOptimization(true)
            prefs.setDnsFilterEnabled(currentState.dnsFilterEnabled)
            AppLog.i(TAG, "startChain: pending flag set")

            // Повторная проверка состояния (защита от race condition)
            val freshState: MainUiState = getState()
            if (freshState.isAccessibilityEnabled) {
                AppLog.i(
                    TAG,
                    "startChain: accessibility already enabled, starting service directly"
                )
                val intent: Intent = Intent(app, AdbEnablerService::class.java).apply {
                    action = AdbEnablerService.ACTION_START_CHAIN
                }
                app.startService(intent)
            } else {
                AppLog.i(TAG, "startChain: opening accessibility settings")
                ChainFlags.waitingAccessibilityReturn = true
                update { it.copy(showAccessibilityDialog = true) }
            }
        }
    }

    /**
     * Сбрасывает состояние redirect-логики.
     * Вызывается при успешном завершении или отмене цепочки.
     */
    private fun resetRedirectFlow() {
        lastRedirect = Redirect.NONE
        restrictedFlowStarted = false
    }

    // ═══════════════════════════════════════════════════════════════
    // Откат / перезагрузка / dev-mode
    // ═══════════════════════════════════════════════════════════════

    /**
     * Откатывает все изменения оптимизации.
     * Вызывается из диалога подтверждения.
     */
    fun restoreOptimization() {
        if (getState().isWorking) return

        scope.launch {
            // Итог фазы отката: сколько настроек вернулось — из этого собирается экран
            // результата (проценты и таймер ведёт само окно прогресса).
            var restoreTotal = 0
            var restoreRestored = 0
            var restoreCanceled = false
            // Отчёт отката: четыре состояния (applied / already_original / unreadable / failed)
            // и перечни невосстановленных шагов — их собирает onStepResult ниже.
            var restoreApplied = 0
            var restoreAlreadyOriginal = 0
            var restoreUnreadable = 0
            var restoreFailed = 0
            var restoreUnreadableSteps: List<String> = emptyList()
            var restoreFailedSteps: List<String> = emptyList()
            try {
                update { it.copy(isWorking = true, progress = 0f) }
                val deps: AppDependencies = XiaoHyperApp.testDeps ?: (app as XiaoHyperApp).deps

                // checked_before читаем ДО Pro-restore: restore() очищает снапшот.
                val checkedBeforeStates = prefs.getSimpleToggleStates()

                // Канал отката выбирается по ФАКТУ применения, а не «оба всегда»:
                // Простой режим (тумблеры по checked_before) — через Accessibility,
                // Pro (системные настройки/пакеты/DNS) — через ADB/Shizuku. Неприменимый
                // канал не запускаем и не рапортуем его ошибку: прежняя логика всегда
                // поднимала ADB, и на устройстве без ADB откат одного простого тумблера
                // заканчивался «Не удалось подключиться для восстановления»
                // (diag-dumps/after/xhc_share_1789926451487.log.txt, 00:46–00:47).
                AppLog.i(TAG, "restoreOptimization: channels simple=${checkedBeforeStates.size}")

                // 1) Простой режим: возврат тумблеров в значение на момент тумблера.
                val simpleSteps = prefs.getSimpleToggledSteps()
                var simpleOk = true
                // Откат обязан идти В ОКНЕ ПРОГРЕССА, как основной прогон: без окна MIUI
                // не поднимает приложения шагов из-под нашего foreground
                // (`App not ready … fg=com.xiaohypercleaner`), и откат вернул 3/16
                // (прогон rmuzrpqgi: foreign_window / no_screen_opened / not_applicable).
                val overlay = OverlayPermissionProbe.isGranted(app)
                if (simpleSteps.isNotEmpty()) {
                    val svc = AdbEnablerService.instance
                    if (svc != null) {
                        restoreTotal = simpleSteps.size
                        AppLog.i(
                            TAG,
                            "restoreOptimization: reversing ${simpleSteps.size} simple toggles " +
                                "(overlay=$overlay)"
                        )
                        if (overlay) {
                            // У отмены в фазе отката свой итог: «часть изменений не возвращена».
                            OverlayController.setOnRestoreCancel {
                                restoreCanceled = true
                                AppLog.i(TAG, "restoreOptimization: cancelled by user")
                            }
                            OverlayController.startAutomation(
                                app,
                                restoreTotal,
                                OverlayController.MODE_RESTORE
                            )
                        }
                        // Исходы шагов отката (applied / already_original / unreadable, признак
                        // relaunch) — задел отчёта отката: сводка идёт в лог, экран результата
                        // собирается отдельной задачей 1.2 из этого же списка.
                        val reverseOutcomes = mutableListOf<ReverseStepResult>()
                        simpleOk = svc.reverseSimpleToggles(
                            stepIds = simpleSteps,
                            checkedBeforeStates = checkedBeforeStates,
                            requireOverlay = overlay,
                            shouldStop = { restoreCanceled },
                            onStep = { index, total, title ->
                                restoreTotal = total
                                if (overlay) {
                                    // Номер шага и подпись — в окне прогресса; проценты
                                    // и таймер оно считает само.
                                    OverlayController.updateAutomation(app, index, total, title)
                                    OverlayController.updateStatus(
                                        app,
                                        app.getString(R.string.restore_status_step, title)
                                    )
                                }
                            },
                            onStepDone = { _, ok -> if (ok) restoreRestored++ },
                            onStepResult = { r ->
                                reverseOutcomes += r
                                if (r.outcome == ReverseOutcome.UNREADABLE) {
                                    AppLog.w(
                                        TAG,
                                        "restoreOptimization: ${r.stepId} not restored — " +
                                            "unreadable (${r.reason ?: "no_value"})"
                                    )
                                }
                            },
                            onProgress = { p -> update { it.copy(progress = p) } }
                        )
                        val outcomes = reverseOutcomes.groupingBy { it.outcome }.eachCount()
                        AppLog.i(
                            TAG,
                            "restoreOptimization: reverse outcomes $outcomes" +
                                ", relaunchUsed=" + reverseOutcomes.count { it.relaunchUsed }
                        )
                        restoreApplied = outcomes[ReverseOutcome.APPLIED] ?: 0
                        restoreAlreadyOriginal = outcomes[ReverseOutcome.ALREADY_ORIGINAL] ?: 0
                        restoreUnreadable = outcomes[ReverseOutcome.UNREADABLE] ?: 0
                        restoreFailed = outcomes[ReverseOutcome.FAILED] ?: 0
                        restoreUnreadableSteps = reverseOutcomes
                            .filter { it.outcome == ReverseOutcome.UNREADABLE }
                            .map { localizedStepTitle(it.stepId) }
                        restoreFailedSteps = reverseOutcomes
                            .filter { it.outcome == ReverseOutcome.FAILED }
                            .map { localizedStepTitle(it.stepId) }
                    } else {
                        AppLog.w(TAG, "restoreOptimization: accessibility offline, skip simple reverse")
                        simpleOk = false
                    }
                } else {
                    AppLog.i(TAG, "restoreOptimization: simple channel not needed")
                }

                // 2) Pro-канал: ADB/Shizuku-restore только при незакрытом снапшоте.
                // Отменённый откат дальше не идёт: система остаётся в состоянии, до
                // которого пользователь его остановил.
                var adbOk = true
                var proPending = false
                if (restoreCanceled) {
                    AppLog.i(TAG, "restoreOptimization: cancelled — pro channel skipped")
                } else {
                    val engine = deps.newEngine()
                    proPending = engine.hasPendingRestore()
                    if (proPending) {
                        AppLog.i(TAG, "restoreOptimization: pro channel (ADB/Shizuku) has changes to revert")
                        adbOk = runCatching {
                            engine.restore(
                                OptimizationEngine.Callbacks(
                                    onProgress = { p: Float -> update { it.copy(progress = p * 0.4f) } }
                                ),
                                // Провал Pro-канала не поднимает финальный диалог: откат сам
                                // отчитывается экраном результата, а диалог «провал» посреди
                                // отката появлялся после успешно возвращённых тумблеров
                                // (прогон 23–24.10).
                                notifyFailure = false
                            )
                        }.getOrDefault(false)
                        if (!adbOk) {
                            AppLog.w(
                                TAG,
                                "restoreOptimization: pro channel not restored " +
                                    "(ADB/Shizuku unavailable, snapshot kept)"
                            )
                        }
                    } else {
                        AppLog.i(TAG, "restoreOptimization: pro channel not needed (no pending snapshot)")
                    }
                }

                // Экран результата отката — из окна прогресса: фазу закрывает showResult
                // («один show на фазу»). Числа честные и при отмене: сколько успело вернуться.
                if (overlay && restoreTotal > 0) {
                    OverlayController.showResult(
                        ctx = app,
                        completed = restoreRestored,
                        total = restoreTotal,
                        failed = (restoreTotal - restoreRestored).coerceAtLeast(0),
                        skipped = 0,
                        notifSteps = emptyList(),
                        alreadyOffSteps = emptyList(),
                        mode = OverlayController.MODE_RESTORE,
                        restoreApplied = restoreApplied,
                        restoreAlreadyOriginal = restoreAlreadyOriginal,
                        restoreUnreadable = restoreUnreadable,
                        restoreUnreadableSteps = restoreUnreadableSteps,
                        restoreFailedSteps = restoreFailedSteps
                    )
                }

                prefs.clearSimpleToggledSteps()
                prefs.setHiddenSettingsApplied(false)
                // Триггер диалога неполного отката — чистое решение (см.
                // [restoreIncompleteDecision]): `simpleOk` возвращает `okCount > 0`, поэтому
                // прогон 21/23 с FAILED=1 и UNREADABLE=1 не поднимал диалог при живом Pro-канале
                // (прогон rmvpkautn). Повтор предлагается только там, где он лечит.
                val decision = restoreIncompleteDecision(
                    canceled = restoreCanceled,
                    simpleStepsPresent = simpleSteps.isNotEmpty(),
                    simpleOk = simpleOk,
                    failedSteps = restoreFailedSteps,
                    unreadable = restoreUnreadable,
                    proPending = proPending,
                    adbOk = adbOk
                )
                update {
                    it.copy(
                        isWorking = false,
                        isOptimized = false,
                        restoreFailed = decision.showDialog,
                        // Списки невосстановленных шагов идут в диалог: раньше экран
                        // неполного отката был тупиком с одной кнопкой «закрыть».
                        restoreFailedSteps = if (decision.showDialog) restoreFailedSteps else emptyList(),
                        restoreUnreadableSteps =
                            if (decision.showDialog) restoreUnreadableSteps else emptyList(),
                        // «Нет сохранённого значения» повтором не лечится: кнопка повтора
                        // показывается только когда решение её разрешает.
                        restoreRetryOffered = decision.offerRetry
                    )
                }
            } catch (e: CancellationException) {
                // Симметрично прямому каналу: отмена отката не пишет провал и не трогает
                // снапшот (clearSimpleToggledSteps ниже недостижим при проброшенном
                // исключении), иначе остановленный пользователем откат рапортовал бы failed.
                AppLog.i(TAG, "restoreOptimization: cancelled")
                throw e
            } catch (e: Exception) {
                AppLog.e(TAG, "restore failed: ${e.message}", e)
                // Исключение — неполный откат без разобранных исходов: списки прошлого отката
                // в диалог не тащим, повтор предлагаем (та же политика, что у решения).
                update {
                    it.copy(
                        isWorking = false,
                        restoreFailed = true,
                        restoreFailedSteps = emptyList(),
                        restoreUnreadableSteps = emptyList(),
                        restoreRetryOffered = true
                    )
                }
            } finally {
                OverlayController.setOnRestoreCancel(null)
            }
        }
    }

    /**
     * Подтверждает перезагрузку устройства.
     * Вызывается из диалога подтверждения.
     */
    fun confirmReboot() {
        update { it.copy(showRebootDialog = false, isWorking = true) }

        scope.launch {
            try {
                // Автоперезагрузка только через root — без ADB/Shizuku fallback
                val root = RootExecutor()
                if (!root.isAvailable()) {
                    AppLog.w(TAG, "confirmReboot: root unavailable — abort")
                    update { it.copy(isWorking = false, rebootFailed = true) }
                    return@launch
                }
                val engine = OptimizationEngine(root)
                val ok: Boolean = engine.reboot()
                update { it.copy(isWorking = false, rebootFailed = !ok) }
            } catch (e: Exception) {
                AppLog.e(TAG, "reboot failed: ${e.message}", e)
                update { it.copy(isWorking = false, rebootFailed = true) }
            }
        }
    }

    /** Показывает диалог подтверждения перезагрузки */
    fun requestReboot() = update { it.copy(showRebootDialog = true) }

    /** Скрывает диалог подтверждения перезагрузки */
    fun dismissRebootDialog() = update { it.copy(showRebootDialog = false) }

    /** Скрывает диалог ошибки перезагрузки */
    fun dismissRebootFailed() = update { it.copy(rebootFailed = false) }

    /** Скрывает диалог ошибки отката */
    fun dismissRestoreFailed() = update { it.copy(restoreFailed = false) }

    /**
     * Повторяет попытку после диалога "нужен режим разработчика".
     * Перезапускает AdbEnablerService с ACTION_RETRY_DEV.
     */
    fun devModeDialogRetry() {
        AppLog.i(TAG, "devModeDialog: retry — resuming chain (service will restart overlay)")
        update { it.copy(showDevModeDialog = false) }
        val intent: Intent = Intent(app, AdbEnablerService::class.java).apply {
            action = AdbEnablerService.ACTION_RETRY_DEV
        }
        app.startService(intent)
    }

    /**
     * Отменяет цепочку после диалога "нужен режим разработчика".
     * Вызывает OverlayController.triggerCancel() для остановки оверлея.
     */
    fun devModeDialogCancel() {
        AppLog.i(TAG, "devModeDialog: cancel — stopping chain")
        update { it.copy(showDevModeDialog = false) }
        OverlayController.triggerCancel()
    }
}