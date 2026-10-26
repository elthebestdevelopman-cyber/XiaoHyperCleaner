package com.xiaohypercleaner.service

import com.xiaohypercleaner.data.SimpleSteps
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Откат Simple Mode: честный третий исход и возврат значений из снапшота.
 *
 * Прогон rmv2kgdf3: откат `ux_program#extra:…` не нашёл значения в снапшоте, подставил
 * инверсию `targetChecked` и отчитался `success` — дефект был невидим. Тест падает именно
 * на подмене значения: фейковый раннер НЕ должен получить `!original.targetChecked`, а
 * шаг без значения снапшота не должен запускаться вовсе.
 *
 * Тест идёт через потребляющий слой — цикл, которым пользуется
 * [AdbEnablerService.reverseSimpleToggles], а не через разбор ключа.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class ReverseRollbackTest {

    private fun step(id: String, targetChecked: Boolean) = SimpleSteps.Step(
        id = id,
        titleRu = "Шаг $id",
        titleEn = "Step $id",
        descRu = "",
        descEn = "",
        intents = emptyList(),
        searchTexts = emptyList(),
        targetChecked = targetChecked,
        manualHintRu = "",
        manualHintEn = ""
    )

    /** Прогон отката с записью того, что ушло в раннер и что вернулось потребителю. */
    private class Harness(
        private val steps: List<SimpleSteps.Step>,
        private val report: (SimpleSteps.Step) -> StepRunReport
    ) {
        val runCalls = mutableListOf<SimpleSteps.Step>()
        val titles = mutableListOf<String>()
        val results = mutableListOf<ReverseStepResult>()
        val done = mutableListOf<Pair<String, Boolean>>()
        val progress = mutableListOf<Float>()

        private val runner = ReverseToggleRunner(
            findStep = { id -> steps.firstOrNull { it.id == id } },
            runStep = { s, overlay ->
                if (!overlay) throw AssertionError("откат обязан идти в окне прогресса")
                runCalls += s
                report(s)
            },
            log = {}
        )

        fun run(snapshot: Map<String, Boolean>): Boolean = runBlocking {
            runner.run(
                stepIds = LinkedHashSet(steps.map { it.id }),
                checkedBeforeStates = snapshot,
                requireOverlay = true,
                shouldStop = { false },
                onStep = { _, _, title -> titles += title },
                onStepDone = { id, ok -> done += id to ok },
                onStepResult = { results += it },
                onProgress = { progress += it }
            )
        }
    }

    @Test
    fun `step without checked_before is unreadable and inversion is never substituted`() {
        val h = Harness(listOf(step("ux_program", targetChecked = false))) {
            StepRunReport(SimpleRunner.Result(true, "toggled"))
        }

        val ok = h.run(emptyMap())

        assertFalse("шаг без значения снапшота не считается восстановленным", ok)
        assertTrue("раннер не должен получить подставленную инверсию", h.runCalls.isEmpty())
        assertTrue("заголовок невыполняемого шага в UI не отправляется", h.titles.isEmpty())
        assertEquals(listOf("ux_program" to false), h.done)
        assertEquals(listOf(ReverseOutcome.UNREADABLE), h.results.map { it.outcome })
        assertEquals("no_checked_before", h.results[0].reason)
        assertEquals("прогресс обязан двигаться и на этом исходе", listOf(1f), h.progress)
    }

    @Test
    fun `unreadable step does not stop the rollback`() {
        val h = Harness(listOf(step("a", targetChecked = false), step("b", targetChecked = false))) {
            StepRunReport(SimpleRunner.Result(true, "toggled"))
        }

        val ok = h.run(mapOf("b" to true))

        assertTrue(ok)
        assertEquals(listOf("b"), h.runCalls.map { it.id })
        assertEquals(
            listOf(ReverseOutcome.UNREADABLE, ReverseOutcome.APPLIED),
            h.results.map { it.outcome }
        )
        assertEquals(listOf(0.5f, 1f), h.progress)
    }

    @Test
    fun `rollback preserves the plan order in reverse and folders follow msa`() {
        // Откат — зеркало форварда (D6, прогон rmvh7h6xq): чекбоксы рекомендаций в папках
        // существуют только при включённом msa, поэтому в форварде папки идут первыми,
        // а в откате обязаны идти последними. Порядок здесь — из настоящего каталога:
        // фейковый planIndex не подставляется.
        val ids = listOf("folder_recommendations", "msa", "sys_recommendations")
        val h = Harness(ids.map { step(it, targetChecked = false) }) {
            StepRunReport(SimpleRunner.Result(true, "toggled"))
        }

        h.run(ids.associateWith { true })

        assertEquals(
            "откат идёт по убыванию индекса плана",
            listOf("sys_recommendations", "msa", "folder_recommendations"),
            h.runCalls.map { it.id }
        )
        assertTrue(
            "папки возвращаются ПОСЛЕ msa",
            h.runCalls.map { it.id }.indexOf("folder_recommendations") >
                h.runCalls.map { it.id }.indexOf("msa")
        )
    }

    @Test
    fun `steps outside the plan keep their relative order`() {
        // Легаси-ключ и зеркало могут принести id, которых в плане нет. У них нет индекса,
        // поэтому они сохраняют порядок входа и уходят в конец — отчёт всё равно
        // `step_not_in_plan`, но порядок остальных шагов от них не зависит.
        val ids = listOf("legacy_one", "legacy_two", "legacy_three")
        val h = Harness(ids.map { step(it, targetChecked = false) }) {
            StepRunReport(SimpleRunner.Result(true, "toggled"))
        }

        h.run(ids.associateWith { true })

        assertEquals(ids, h.runCalls.map { it.id })
    }

    @Test
    fun `checked_before goes to the runner as the target state`() {
        val h = Harness(listOf(step("carousel", targetChecked = false))) {
            StepRunReport(SimpleRunner.Result(true, "toggled"))
        }

        h.run(mapOf("carousel" to true))

        assertEquals(1, h.runCalls.size)
        assertTrue("возврат идёт к значению снапшота, а не к инверсии target", h.runCalls[0].targetChecked)
        assertEquals(listOf("Шаг carousel"), h.titles)
        assertEquals(ReverseOutcome.APPLIED, h.results[0].outcome)
        assertTrue(h.done[0].second)
    }

    @Test
    fun `step already in original state is already_original`() {
        val h = Harness(listOf(step("themes", targetChecked = false))) {
            StepRunReport(SimpleRunner.Result(true, "already_off"))
        }

        val ok = h.run(mapOf("themes" to false))

        assertTrue("уже исходное состояние — восстановлено", ok)
        assertEquals(ReverseOutcome.ALREADY_ORIGINAL, h.results[0].outcome)
        assertTrue(h.results[0].ok)
    }

    @Test
    fun `failed step is not reported as restored`() {
        val h = Harness(listOf(step("shareme", targetChecked = false))) {
            StepRunReport(SimpleRunner.Result(false, "verify_failed"))
        }

        val ok = h.run(mapOf("shareme" to true))

        assertFalse(ok)
        assertEquals(ReverseOutcome.FAILED, h.results[0].outcome)
        assertFalse(h.results[0].ok)
    }

    @Test
    fun `relaunch flag and extra outcomes reach the report`() {
        val h = Harness(listOf(step("browser_sys", targetChecked = false))) {
            StepRunReport(
                result = SimpleRunner.Result(true, "toggled"),
                relaunchUsed = true,
                extras = listOf(
                    ReverseExtraResult("Персонализация услуг", ReverseOutcome.APPLIED),
                    ReverseExtraResult(
                        "Персонализация контент-услуг",
                        ReverseOutcome.UNREADABLE,
                        "row_absent"
                    )
                )
            )
        }

        h.run(mapOf("browser_sys" to true))

        assertTrue(h.results[0].relaunchUsed)
        assertEquals(2, h.results[0].extras.size)
        assertEquals(ReverseOutcome.UNREADABLE, h.results[0].extras[1].outcome)
    }

    @Test
    fun `extra row is returned to the snapshot value`() {
        assertEquals(
            ExtraRestoreDecision.Toggle(false, ReverseExtras.REASON_TOGGLED),
            ReverseExtras.decide(rowFound = true, checkedNow = true, snapshotValue = false)
        )
    }

    @Test
    fun `extra row already in snapshot state needs no tap`() {
        assertEquals(
            ExtraRestoreDecision.AlreadyOriginal(ReverseExtras.REASON_ALREADY_ORIGINAL),
            ReverseExtras.decide(rowFound = true, checkedNow = true, snapshotValue = true)
        )
    }

    @Test
    fun `row missing from snapshot is left alone`() {
        assertEquals(
            "строку мы не тумбили — возвращать нечего",
            ExtraRestoreDecision.AlreadyOriginal(ReverseExtras.REASON_NOT_TOGGLED_BY_US),
            ReverseExtras.decide(rowFound = true, checkedNow = false, snapshotValue = null)
        )
    }

    @Test
    fun `absent row with snapshot entry is unreadable even with main switch off`() {
        assertEquals(
            "цель с beforeMain при выключенном главном тумблере — не «выполнена»",
            ExtraRestoreDecision.Unreadable(ReverseExtras.REASON_ROW_ABSENT),
            ReverseExtras.decide(rowFound = false, checkedNow = null, snapshotValue = true)
        )
    }

    @Test
    fun `reverse order flips the group but keeps the phases`() {
        val targets = listOf("row-a", "row-b", "row-c")

        assertEquals(
            "форвард: порядок каталога",
            targets,
            ReverseExtras.orderFor(targets, reverse = false)
        )
        assertEquals(
            "откат: обратный порядок применения внутри группы",
            listOf("row-c", "row-b", "row-a"),
            ReverseExtras.orderFor(targets, reverse = true)
        )
    }

    @Test
    fun `unreadable switch state is not a success either`() {
        // Задел, а не живая ветка: isChecked возвращает Boolean, поэтому checkedNow не бывает
        // null (см. KDoc ReverseExtras.REASON_STATE_UNREADABLE) — тест фиксирует контракт правила.
        assertEquals(
            ExtraRestoreDecision.Unreadable(ReverseExtras.REASON_STATE_UNREADABLE),
            ReverseExtras.decide(rowFound = true, checkedNow = null, snapshotValue = true)
        )
    }

    @Test
    fun `reverse drill step must reach its own screen before drilling`() {
        // Форвард не меняется: решение — бурить с текущего экрана, предикаты не вызываются.
        var forwardReads = 0
        assertEquals(
            ReverseEntryAction.CONTINUE_DRILL,
            ReverseExtras.entryLoopDecision(
                reverse = false,
                onStepScreen = { forwardReads++; false },
                foreignWindow = { forwardReads++; false },
                hasIntents = true,
                attempts = 0,
                maxAttempts = 3,
                immediateEntryDone = false,
                budgetAboveReserveMs = 30_000L
            ).action
        )
        assertEquals("форвард не платит за чтение экрана", 0, forwardReads)

        assertEquals(
            "откат: шаг на своём экране — бурим",
            ReverseEntryAction.CONTINUE_DRILL,
            entryRule(onStepScreen = true)
        )
        assertEquals(
            "откат: нейтральное окно (Настройки, лаунчер, карточки цели) — вход от корня сразу",
            ReverseEntryAction.DRILL_FROM_NEUTRAL,
            entryRule()
        )
        assertEquals(
            "откат: нейтральное окно — вход и без бюджета, и с нулевым потолком попыток",
            ReverseEntryAction.DRILL_FROM_NEUTRAL,
            entryRule(budgetAboveReserveMs = -1L, maxAttempts = 0)
        )
        assertEquals(
            "откат: пустые интенты (попыток нет) на чужом окне — честный провал без цикла повторов",
            ReverseEntryAction.FAIL_SCREEN_NOT_REACHED,
            entryRule(foreign = true, maxAttempts = 0)
        )
        assertEquals(
            "откат: бюджет ниже резерва на вход и тумблер — повтор не выдаётся",
            ReverseEntryAction.FAIL_SCREEN_NOT_REACHED,
            entryRule(foreign = true, budgetAboveReserveMs = -1L)
        )
        assertEquals(
            "откат: чужое окно при живом бюджете и попытках — повтор входа, а не провал",
            ReverseEntryAction.RETRY_ENTRY,
            entryRule(foreign = true)
        )
        assertEquals(
            "откат: чужое окно — провал и без бюджета с попытками",
            ReverseEntryAction.FAIL_SCREEN_NOT_REACHED,
            entryRule(foreign = true, budgetAboveReserveMs = -1L, maxAttempts = 0)
        )
    }

    @Test
    fun `neutral retries are gated by the budget reserve as in the early rule`() {
        // §94 гейтила повтор входа остатком бюджета над резервом; после 64616d0/d0482ac гейт
        // остался только у чужого окна, и нейтральные повторы жгли бюджет (дефект d0482ac:
        // комментарий обещал «пока есть бюджет и потолок»). Теперь гейт общий для двух каналов,
        // а немедленный вход от корня по-прежнему без гейта — решение d0482ac.
        val noBudget = entryDecision(immediateEntryDone = true, budgetAboveReserveMs = -1L)
        assertEquals(
            "нейтральное окно без остатка над резервом: повтор не выдаётся",
            ReverseEntryAction.CONTINUE_DRILL,
            noBudget.action
        )
        assertEquals(ReverseExtras.REASON_BUDGET_BELOW_RESERVE, noBudget.stopReason)

        val withBudget = entryDecision(immediateEntryDone = true)
        assertEquals(ReverseEntryAction.RETRY_ENTRY, withBudget.action)
        assertEquals("первый повтор", 1, withBudget.attempt)
        assertNull("повторы не прекращались", withBudget.stopReason)

        val ceiling = entryDecision(immediateEntryDone = true, maxAttempts = 0)
        assertEquals(ReverseEntryAction.CONTINUE_DRILL, ceiling.action)
        assertEquals(ReverseExtras.REASON_ATTEMPTS_EXHAUSTED, ceiling.stopReason)
    }

    /**
     * Один оборот цикла входа в откате с настройками по умолчанию: интент есть, немедленный вход
     * ещё не сделан, попыток — до потолка, бюджет над резервом. Окно при [onStepScreen]=false и
     * [foreign]=false считается нейтральным. Здесь проверяется ПРАВИЛО; порядок
     * «вход → пересчёт → повторы» — в тестах цикла.
     */
    private fun entryDecision(
        onStepScreen: Boolean = false,
        foreign: Boolean = false,
        budgetAboveReserveMs: Long = 30_000L,
        maxAttempts: Int = 3,
        immediateEntryDone: Boolean = false
    ): ReverseEntryDecision = ReverseExtras.entryLoopDecision(
        reverse = true,
        onStepScreen = { onStepScreen },
        foreignWindow = { foreign },
        hasIntents = true,
        attempts = 0,
        maxAttempts = maxAttempts,
        immediateEntryDone = immediateEntryDone,
        budgetAboveReserveMs = budgetAboveReserveMs
    )

    /** То же решение, но только действие — для проверок, которым причина останова не нужна. */
    private fun entryRule(
        onStepScreen: Boolean = false,
        foreign: Boolean = false,
        budgetAboveReserveMs: Long = 30_000L,
        maxAttempts: Int = 3,
        immediateEntryDone: Boolean = false
    ): ReverseEntryAction = entryDecision(
        onStepScreen = onStepScreen,
        foreign = foreign,
        budgetAboveReserveMs = budgetAboveReserveMs,
        maxAttempts = maxAttempts,
        immediateEntryDone = immediateEntryDone
    ).action

    @Test
    fun `cancellation during rollback is not a failure and does not touch the snapshot`() {
        // Отмена обратного канала симметрична прямому: остановленный откат не рапортует
        // FAILED и не запускает остаток (запись в снапшот идёт из самого раннера и до
        // отменённого шага не доходит). Прогон rmvcp6zzq: причина cancelled уезжала в отчёт
        // провалов, а вместе с ней «не восстановленными» числились и непройденные шаги.
        val steps = listOf(step("a", targetChecked = false), step("b", targetChecked = false))
        val runCalls = mutableListOf<SimpleSteps.Step>()
        val done = mutableListOf<Pair<String, Boolean>>()
        val results = mutableListOf<ReverseStepResult>()
        val progress = mutableListOf<Float>()
        val runner = ReverseToggleRunner(
            findStep = { id -> steps.firstOrNull { it.id == id } },
            runStep = { s, _ ->
                runCalls += s
                throw kotlinx.coroutines.CancellationException("cancelled during rollback")
            },
            log = {}
        )

        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            runBlocking {
                runner.run(
                    stepIds = LinkedHashSet(steps.map { it.id }),
                    checkedBeforeStates = mapOf("a" to true, "b" to true),
                    requireOverlay = true,
                    shouldStop = { false },
                    onStep = { _, _, _ -> },
                    onStepDone = { id, ok -> done += id to ok },
                    onStepResult = { results += it },
                    onProgress = { progress += it }
                )
            }
        }

        assertEquals("отменённый шаг не превращается в FAILED", 0, results.size)
        assertEquals("итог отменённого шага в UI не отправляется", 0, done.size)
        assertEquals("прогресс после отмены не двигается", 0, progress.size)
        assertEquals("остаток отката после отмены не запускается", listOf("a"), runCalls.map { it.id })
    }

    // ─── Триггер диалога неполного отката ────────────────────────────────────────

    /** Решение по триггеру без обвязки: значения по умолчанию — успешный откат. */
    private fun incomplete(
        canceled: Boolean = false,
        simpleStepsPresent: Boolean = true,
        simpleOk: Boolean = true,
        failedSteps: List<String> = emptyList(),
        unreadable: Int = 0,
        proPending: Boolean = false,
        adbOk: Boolean = true
    ): RestoreIncompleteDecision = restoreIncompleteDecision(
        canceled = canceled,
        simpleStepsPresent = simpleStepsPresent,
        simpleOk = simpleOk,
        failedSteps = failedSteps,
        unreadable = unreadable,
        proPending = proPending,
        adbOk = adbOk
    )

    @Test
    fun `failed and unreadable steps raise the dialog with retry while the pro channel is alive`() {
        // Прогон rmvpkautn: {APPLIED=21, UNREADABLE=1, FAILED=1}, Pro-канал жив. Старый триггер
        // (`simpleOk = okCount > 0`) давал false — диалог неполного отката не поднимался.
        val decision = incomplete(failedSteps = listOf("Карусель экрана блокировки"), unreadable = 1)
        assertTrue("неполный откат обязан поднимать диалог", decision.showDialog)
        assertTrue("неподтверждённые шаги лечатся повтором", decision.offerRetry)
    }

    @Test
    fun `fully restored rollback raises no dialog`() {
        val decision = incomplete(proPending = true, adbOk = true)
        assertFalse("чистый откат — молчание", decision.showDialog)
        assertFalse("повтор не предлагается", decision.offerRetry)
    }

    @Test
    fun `offline accessibility with pending steps raises the dialog with retry`() {
        // Списки исходов при оффлайне пусты: без члена «шаги есть, а канал не сработал» диалог
        // не поднялся бы вовсе, хотя откат не выполнялся.
        val decision = incomplete(simpleOk = false)
        assertTrue("откат не выполнялся — диалог обязателен", decision.showDialog)
        assertTrue("повтор имеет смысл: сервис может вернуться", decision.offerRetry)
    }

    @Test
    fun `unreadable only rollback raises the dialog without retry`() {
        // D1: подсказка `restore_result_unreadable_hint` говорит «повторный откат не поможет»,
        // поэтому кнопка «Откатить изменения» здесь не показывается — остаётся «Закрыть».
        val decision = incomplete(unreadable = 1)
        assertTrue("нечитаемые шаги — неполный откат", decision.showDialog)
        assertFalse("повтор не лечит нечитаемые шаги", decision.offerRetry)
    }

    @Test
    fun `unreadable steps with a failed pro channel keep the retry`() {
        // Снапшот Pro сохранён: повтор имеет смысл, когда Shizuku/ADB поднимется.
        val decision = incomplete(unreadable = 1, proPending = true, adbOk = false)
        assertTrue("диалог поднимается", decision.showDialog)
        assertTrue("повтор предлагается из-за Pro-канала", decision.offerRetry)
    }

    @Test
    fun `canceled rollback raises the dialog with retry`() {
        val decision = incomplete(canceled = true)
        assertTrue("отмена пользователем — неполный откат", decision.showDialog)
        assertTrue("прерванный откат можно повторить", decision.offerRetry)
    }
}
