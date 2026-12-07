package dev.siconnect.app.automation

import dev.siconnect.core.*
import kotlinx.serialization.json.JsonObject

/**
 * Workflow preview of what each step needs from the screen. Capabilities with a native background
 * route are classified per step with the capability's own assess() for fixed inputs, the same fact
 * policy and execution use. Inputs computed when the step runs are reported as conditional, never
 * predicted.
 */
internal object BackgroundExecution {
    enum class Kind { BACKGROUND_ONLY, REQUIRES_FOREGROUND_SCREEN, MAY_REQUIRE_SCREEN, DEPENDS_ON_INPUTS, PERMISSION_OR_BACKEND_DEPENDENT, UNKNOWN, PRIVATE_DISPLAY }
    private enum class StepRoute { BACKGROUND, SCREEN, MAY_OPEN_SCREEN, CONDITIONAL, PRIVATE, UNKNOWN }
    private fun route(step:SkillStep,status:CapabilityStatus?,assess:(String,JsonObject)->RiskAssessment?):StepRoute {
        val d=status?.descriptor ?: return StepRoute.UNKNOWN
        if(d.offersNativeBackgroundRoute()) {
            if(Templates.isDynamic(step.args)) return StepRoute.CONDITIONAL
            return when(assess(step.capability,step.args)?.nativeBackgroundOnly) {
                true->StepRoute.BACKGROUND; false->StepRoute.MAY_OPEN_SCREEN; null->StepRoute.CONDITIONAL
            }
        }
        return when(d.interaction) {
            InteractionMode.BACKGROUND->StepRoute.BACKGROUND
            InteractionMode.SCREEN->StepRoute.SCREEN
            InteractionMode.MAY_OPEN_SCREEN->StepRoute.MAY_OPEN_SCREEN
            InteractionMode.ISOLATED_SCREEN->StepRoute.PRIVATE
            InteractionMode.UNSPECIFIED->StepRoute.UNKNOWN
        }
    }
    fun classify(definition:SkillDefinition,catalog:List<CapabilityStatus>,assess:(String,JsonObject)->RiskAssessment?={_,_->null}):Kind {
        val statuses=definition.steps.map {step->catalog.firstOrNull {it.descriptor.id==step.capability}}
        val routes=definition.steps.zip(statuses).map {(step,status)->route(step,status,assess)}
        return when {
            StepRoute.SCREEN in routes->Kind.REQUIRES_FOREGROUND_SCREEN
            StepRoute.MAY_OPEN_SCREEN in routes->Kind.MAY_REQUIRE_SCREEN
            StepRoute.CONDITIONAL in routes->Kind.DEPENDS_ON_INPUTS
            routes.isEmpty() || StepRoute.UNKNOWN in routes->Kind.UNKNOWN
            statuses.any {it?.availability?.isExecutable!=true}->Kind.PERMISSION_OR_BACKEND_DEPENDENT
            StepRoute.PRIVATE in routes->Kind.PRIVATE_DISPLAY
            else->Kind.BACKGROUND_ONLY
        }
    }
    fun description(definition:SkillDefinition,catalog:List<CapabilityStatus>,assess:(String,JsonObject)->RiskAssessment?={_,_->null}):String=when(classify(definition,catalog,assess)) {
        Kind.BACKGROUND_ONLY->"Runs without opening the screen"
        Kind.REQUIRES_FOREGROUND_SCREEN->"Requires the phone's screen"
        Kind.MAY_REQUIRE_SCREEN->"May need the screen, depending on the action"
        Kind.DEPENDS_ON_INPUTS->"Runs in the background unless a step's inputs, known only when it runs, select an external app or the shared screen"
        Kind.PERMISSION_OR_BACKEND_DEPENDENT->"Background execution needs permission or backend attention"
        Kind.UNKNOWN->"Screen requirements are not specified by this workflow"
        Kind.PRIVATE_DISPLAY->"Uses a private app display; requires an awake, unlocked phone"
    }
}
