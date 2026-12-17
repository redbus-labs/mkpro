package com.mkpro.routing;

import com.google.adk.models.decision.DecisionCriterion;
import com.google.adk.models.decision.DecisionResponse;
import com.google.adk.models.decision.DecisionResult;
import com.google.adk.models.decision.IDecisionModel;
import com.google.genai.types.Content;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.mkpro.core.MkProContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

public class FastRouteEvaluatorTest {

    private MkProContext context;
    private MarkovRouter router;
    private String prevDecisionRouterProp;

    @BeforeEach
    void setUp() {
        prevDecisionRouterProp = System.getProperty("mkpro.decision.router.enabled");
        // Default existing Markov fallback tests run deterministically offline without calling external Gemini API
        System.setProperty("mkpro.decision.router.enabled", "false");
        FastRouteEvaluator.setDecisionModelOverride(null);

        context = new MkProContext();
        router = new MarkovRouter();
        context.setMarkovRouter(router);
    }

    @AfterEach
    void tearDown() {
        FastRouteEvaluator.setDecisionModelOverride(null);
        if (prevDecisionRouterProp == null) {
            System.clearProperty("mkpro.decision.router.enabled");
        } else {
            System.setProperty("mkpro.decision.router.enabled", prevDecisionRouterProp);
        }
    }

    @Test
    void testEmptyOrNullInput() {
        FastRouteEvaluator.EvaluationResult nullResult = FastRouteEvaluator.evaluate(null, context);
        assertFalse(nullResult.shouldDirectDispatch);

        FastRouteEvaluator.EvaluationResult emptyResult = FastRouteEvaluator.evaluate("", context);
        assertFalse(emptyResult.shouldDirectDispatch);
    }

    @Test
    void testNullContext() {
        FastRouteEvaluator.EvaluationResult result = FastRouteEvaluator.evaluate("some prompt", null);
        assertFalse(result.shouldDirectDispatch);
    }

    @Test
    void testCompoundTaskGuardrail() {
        String[] compoundPrompts = {
            "do step 1 then do step 2",
            "fix bug and then run tests",
            "clean project after that deploy",
            "first compile then test"
        };

        for (String prompt : compoundPrompts) {
            FastRouteEvaluator.EvaluationResult result = FastRouteEvaluator.evaluate(prompt, context);
            assertFalse(result.shouldDirectDispatch, "Expected no direct dispatch for: " + prompt);
            assertNotNull(result.reason);
            assertTrue(result.reason.toLowerCase().contains("compound"),
                "Expected reason to contain 'compound' for: " + prompt);
        }
    }

    @Test
    void testInsufficientObservations() {
        FastRouteEvaluator.EvaluationResult res0 = FastRouteEvaluator.evaluate("write unit test", context);
        assertFalse(res0.shouldDirectDispatch);

        for (int i = 0; i < 20; i++) {
            router.recordTransition(IntentClassifier.TaskCategory.TESTING, null, "Tester");
        }
        assertEquals(20, router.getTotalObservations());

        FastRouteEvaluator.EvaluationResult res20 = FastRouteEvaluator.evaluate("write unit test", context);
        assertFalse(res20.shouldDirectDispatch);
    }

    @Test
    void testDirectAgentKeywordMatch() {
        for (int i = 0; i < 25; i++) {
            router.recordTransition(IntentClassifier.TaskCategory.CODING, null, "Coder");
        }

        IntentClassifier.registerAgentKeywords("Coder", List.of("coder", "@coder"));

        FastRouteEvaluator.EvaluationResult result = FastRouteEvaluator.evaluate("@coder fix the bug", context);
        assertTrue(result.shouldDirectDispatch);
        assertEquals("Coder", result.targetAgent);
        assertEquals(1.0, result.confidence, 0.0001);
    }

    @Test
    void testHighConfidenceMarkovRouting() {
        for (int i = 0; i < 25; i++) {
            router.recordTransition(IntentClassifier.TaskCategory.TESTING, null, "Tester");
        }

        FastRouteEvaluator.EvaluationResult result = FastRouteEvaluator.evaluate("write unit tests for pytest assertion", context);
        assertTrue(result.shouldDirectDispatch);
        assertEquals("Tester", result.targetAgent);
        assertTrue(result.confidence >= 0.65);
    }

    @Test
    void testAndroidDevNormalizedToCoderUnlessMobileKeywordsPresent() {
        for (int i = 0; i < 25; i++) {
            router.recordTransition(IntentClassifier.TaskCategory.CODING, null, "AndroidDev");
        }

        IntentClassifier.registerAgentKeywords("AndroidDev", List.of("android", "apk", "adb", "logcat", "jetpack", "androidmanifest"));

        // Non-Android coding prompt should be normalized from AndroidDev to Coder
        FastRouteEvaluator.EvaluationResult nonAndroidResult = FastRouteEvaluator.evaluate(
            "implement a new Java service method to fix bug", context
        );
        assertTrue(nonAndroidResult.shouldDirectDispatch);
        assertEquals("Coder", nonAndroidResult.targetAgent);

        // Explicit Android prompt should route to AndroidDev
        FastRouteEvaluator.EvaluationResult androidResult = FastRouteEvaluator.evaluate(
            "fix the android adb logcat crash", context
        );
        assertTrue(androidResult.shouldDirectDispatch);
        assertEquals("AndroidDev", androidResult.targetAgent);
    }

    @Test
    void testGeminiDecisionModelDirectSpecialistDispatch() {
        System.setProperty("mkpro.decision.router.enabled", "true");
        FastRouteEvaluator.setDecisionModelOverride(createMockDecisionModel(
            FastRouteEvaluator.MODE_DIRECT_SPECIALIST, 0.99,
            "GitAgent", 0.98
        ));

        // Even with 0 Markov observations, Tier-1 GeminiDecision routes directly at 0 output tokens
        FastRouteEvaluator.EvaluationResult result = FastRouteEvaluator.evaluate(
            "stage and commit my changes with a semantic message", context
        );

        assertTrue(result.shouldDirectDispatch);
        assertTrue(result.evaluatedByDecisionModel);
        assertEquals("GitAgent", result.targetAgent);
        assertEquals(IntentClassifier.TaskCategory.GIT, result.category);
        assertEquals(0.98, result.confidence, 0.0001);
        assertEquals("gemini_decision_model", result.reason);
    }

    @Test
    void testGeminiDecisionModelCoordinatorOrchestrationFallback() {
        System.setProperty("mkpro.decision.router.enabled", "true");
        FastRouteEvaluator.setDecisionModelOverride(createMockDecisionModel(
            FastRouteEvaluator.MODE_COORDINATOR_ORCHESTRATION, 0.95,
            "Architect", 0.60
        ));

        FastRouteEvaluator.EvaluationResult result = FastRouteEvaluator.evaluate(
            "coordinate a full architectural review alongside a parallel security and database audit", context
        );

        assertFalse(result.shouldDirectDispatch);
        assertTrue(result.evaluatedByDecisionModel);
        assertEquals("Coordinator", result.targetAgent);
        assertEquals("gemini_decision_coordinator_orchestration", result.reason);
    }

    @Test
    void testGeminiDecisionModelLowConfidenceFallsBackToCoordinator() {
        System.setProperty("mkpro.decision.router.enabled", "true");
        FastRouteEvaluator.setDecisionModelOverride(createMockDecisionModel(
            FastRouteEvaluator.MODE_DIRECT_SPECIALIST, 0.85,
            "Coder", 0.55 // Below DECISION_MODEL_CONFIDENCE_THRESHOLD (0.72)
        ));

        FastRouteEvaluator.EvaluationResult result = FastRouteEvaluator.evaluate(
            "help me with this thing", context
        );

        assertFalse(result.shouldDirectDispatch);
        assertTrue(result.evaluatedByDecisionModel);
        assertEquals("gemini_decision_below_threshold", result.reason);
    }

    private static IDecisionModel createMockDecisionModel(String modeDecision, double modeConf,
                                                          String specialistDecision, double specialistConf) {
        return new IDecisionModel() {
            @Override
            public List<DecisionResult> decide(String text, List<DecisionCriterion> criteria) {
                return buildResults();
            }

            @Override
            public DecisionResponse decideWithUsage(List<Content> contents, List<DecisionCriterion> criteria) {
                GenerateContentResponseUsageMetadata usage = GenerateContentResponseUsageMetadata.builder()
                        .promptTokenCount(420)
                        .candidatesTokenCount(0)
                        .totalTokenCount(420)
                        .build();
                return new DecisionResponse(buildResults(), usage);
            }

            private List<DecisionResult> buildResults() {
                List<DecisionResult> list = new ArrayList<>();

                DecisionResult modeRes = new DecisionResult();
                modeRes.setCriterion("execution_mode");
                modeRes.setType("choice");
                modeRes.setDecision(modeDecision);
                modeRes.setConfidence(modeConf);
                modeRes.setProbability(modeConf);
                modeRes.setProbabilities(Map.of(modeDecision, modeConf));
                list.add(modeRes);

                DecisionResult specRes = new DecisionResult();
                specRes.setCriterion("target_specialist");
                specRes.setType("choice");
                specRes.setDecision(specialistDecision);
                specRes.setConfidence(specialistConf);
                specRes.setProbability(specialistConf);
                specRes.setProbabilities(Map.of(specialistDecision, specialistConf));
                list.add(specRes);

                return list;
            }
        };
    }
}
