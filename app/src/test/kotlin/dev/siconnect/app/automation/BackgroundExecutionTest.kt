package dev.siconnect.app.automation

import dev.siconnect.core.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class BackgroundExecutionTest {
    private fun status(mode:InteractionMode,available:Availability=Availability.IMPLEMENTED)=CapabilityStatus(CapabilityDescriptor(
        "fixture.operation",title="Fixture",description="Fixture",inputSchema=objectSchema(),backend=BackendKind.NATIVE,risk=RiskClass.READ_ONLY,interaction=mode),available)
    private val definition=SkillDefinition("fixture.workflow",1,"Fixture",steps=listOf(SkillStep("test","fixture.operation")))
    @Test fun screenAndPossibleScreenAreDistinct() {
        assertEquals(BackgroundExecution.Kind.REQUIRES_FOREGROUND_SCREEN,BackgroundExecution.classify(definition,listOf(status(InteractionMode.SCREEN))))
        assertEquals(BackgroundExecution.Kind.MAY_REQUIRE_SCREEN,BackgroundExecution.classify(definition,listOf(status(InteractionMode.MAY_OPEN_SCREEN))))
    }
    @Test fun unavailableBackgroundIsNotPresentedAsReady() {
        assertEquals(BackgroundExecution.Kind.BACKGROUND_ONLY,BackgroundExecution.classify(definition,listOf(status(InteractionMode.BACKGROUND))))
        assertEquals(BackgroundExecution.Kind.PERMISSION_OR_BACKEND_DEPENDENT,BackgroundExecution.classify(definition,listOf(status(InteractionMode.BACKGROUND,Availability.PERMISSION_REQUIRED))))
    }
    @Test fun privateDisplayIsDistinctFromNativeBackgroundAndSharedScreen() {
        assertEquals(BackgroundExecution.Kind.PRIVATE_DISPLAY,BackgroundExecution.classify(definition,listOf(status(InteractionMode.ISOLATED_SCREEN))))
        assertEquals(BackgroundExecution.Kind.PERMISSION_OR_BACKEND_DEPENDENT,BackgroundExecution.classify(definition,listOf(status(InteractionMode.ISOLATED_SCREEN,Availability.PRIVILEGE_REQUIRED))))
    }
    @Test fun unknownAndMissingMetadataStayUnknown() {
        assertEquals(BackgroundExecution.Kind.UNKNOWN,BackgroundExecution.classify(definition,emptyList()))
        assertEquals(BackgroundExecution.Kind.UNKNOWN,BackgroundExecution.classify(definition,listOf(status(InteractionMode.UNSPECIFIED))))
    }

    // clock.timer_start's shape: a native, possibly-screen tool whose own assess() picks the route per call.
    private val timer=CapabilityStatus(CapabilityDescriptor("clock.timer_start",title="Timer",description="Timer",inputSchema=objectSchema(),
        backend=BackendKind.NATIVE,risk=RiskClass.MODERATE_IMPACT,interaction=InteractionMode.MAY_OPEN_SCREEN,hasBackgroundRoute=true),Availability.IMPLEMENTED)
    private val timerRoute={_:String,args:JsonObject->RiskAssessment(RiskClass.MODERATE_IMPACT,"Timer",nativeBackgroundOnly=args["packageName"]==null)}
    private fun timerFlow(vararg args:Pair<String,String>)=SkillDefinition("fixture.timer",1,"Timer",
        steps=listOf(SkillStep("t","clock.timer_start",JsonObject(args.associate {(k,v)->k to JsonPrimitive(v)}))))
    @Test fun mixedRouteStepsUseTheCapabilitysOwnDecisionAndNeverPredictRuntimeInputs() {
        assertEquals(BackgroundExecution.Kind.BACKGROUND_ONLY,BackgroundExecution.classify(timerFlow("durationSeconds" to "60"),listOf(timer),timerRoute))
        assertEquals(BackgroundExecution.Kind.MAY_REQUIRE_SCREEN,BackgroundExecution.classify(timerFlow("packageName" to "com.example.clock"),listOf(timer),timerRoute))
        assertEquals("A value known only at run time is conditional, not guessed",BackgroundExecution.Kind.DEPENDS_ON_INPUTS,
            BackgroundExecution.classify(timerFlow("packageName" to "\${input.app}"),listOf(timer),timerRoute))
        assertEquals("Without the capability's decision the route stays conditional",BackgroundExecution.Kind.DEPENDS_ON_INPUTS,
            BackgroundExecution.classify(timerFlow("durationSeconds" to "60"),listOf(timer)))
        val mixed=SkillDefinition("fixture.mixed",1,"Mixed",steps=timerFlow("durationSeconds" to "60").steps+SkillStep("s","fixture.operation"))
        assertEquals(BackgroundExecution.Kind.MAY_REQUIRE_SCREEN,BackgroundExecution.classify(mixed,listOf(timer,status(InteractionMode.MAY_OPEN_SCREEN)),timerRoute))
        assertEquals(BackgroundExecution.Kind.BACKGROUND_ONLY,BackgroundExecution.classify(mixed,listOf(timer,status(InteractionMode.BACKGROUND)),timerRoute))
    }
}
