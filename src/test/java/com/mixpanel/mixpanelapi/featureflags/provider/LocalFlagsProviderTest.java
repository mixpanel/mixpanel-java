package com.mixpanel.mixpanelapi.featureflags.provider;

import com.mixpanel.mixpanelapi.featureflags.EventSender;
import com.mixpanel.mixpanelapi.featureflags.config.LocalFlagsConfig;
import com.mixpanel.mixpanelapi.featureflags.model.*;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.mixpanel.mixpanelapi.featureflags.provider.TestUtils.*;
import static org.junit.Assert.*;

/**
 * Unit tests for LocalFlagsProvider.
 * Tests cover all aspects of local feature flag evaluation including fallback behavior,
 * test user configuration, rollout/distribution, runtime evaluation, exposure tracking,
 * readiness checks, and polling.
 */
public class LocalFlagsProviderTest extends BaseFlagsProviderTest {

    private TestableLocalFlagsProvider provider;
    private LocalFlagsConfig config;
    private MockEventSender eventSender;

    // #region Mocks

    /**
     * Testable subclass of LocalFlagsProvider that allows mocking HTTP responses.
     */
    private static class TestableLocalFlagsProvider extends LocalFlagsProvider {
        private final MockHttpProvider httpMock = new MockHttpProvider();

        public TestableLocalFlagsProvider(LocalFlagsConfig config, String sdkVersion, EventSender eventSender) {
            super(config, sdkVersion, eventSender);
        }

        public void setMockResponse(String urlPattern, String response) {
            httpMock.setMockResponse(urlPattern, response);
        }

        public void setMockException(IOException exception) {
            httpMock.setMockException(exception);
        }

        @Override
        protected String httpGet(String urlString) throws IOException {
            return httpMock.mockHttpGet(urlString);
        }
    }

    private static class MockEventSender implements EventSender {
        private final List<ExposureEvent> events = new ArrayList<>();

        static class ExposureEvent {
            String distinctId;
            String eventName;
            JSONObject properties;

            ExposureEvent(String distinctId, String eventName, JSONObject properties) {
                this.distinctId = distinctId;
                this.eventName = eventName;
                this.properties = properties;
            }
        }

        @Override
        public void sendEvent(String distinctId, String eventName, JSONObject properties) {
            events.add(new ExposureEvent(distinctId, eventName, properties));
        }

        public List<ExposureEvent> getEvents() {
            return events;
        }

        public void reset() {
            events.clear();
        }
    }

    /**
     * Testable subclass that captures hash function calls for verification.
     */
    private static class TestableHashingLocalFlagsProvider extends TestableLocalFlagsProvider {

        /**
         * Represents a single hash function call with all parameters.
         */
        public static class HashCall {
            public final String contextValue;
            public final String flagKey;
            public final String hashSalt;
            public final Integer rolloutIndex;  // null for variant hashes
            public final String type;  // "rollout" or "variant"
            public final float result;

            HashCall(String contextValue, String flagKey, String hashSalt,
                    Integer rolloutIndex, String type, float result) {
                this.contextValue = contextValue;
                this.flagKey = flagKey;
                this.hashSalt = hashSalt;
                this.rolloutIndex = rolloutIndex;
                this.type = type;
                this.result = result;
            }
        }

        private final List<HashCall> hashCalls = new ArrayList<>();

        public TestableHashingLocalFlagsProvider(LocalFlagsConfig config,
                                                String sdkVersion,
                                                EventSender eventSender) {
            super(config, sdkVersion, eventSender);
        }

        @Override
        protected float calculateRolloutHash(String contextValue, String flagKey,
                                            String hashSalt, int rolloutIndex) {
            float result = super.calculateRolloutHash(contextValue, flagKey, hashSalt, rolloutIndex);
            // Compute the actual salt used (same logic as parent method)
            String actualSalt = (hashSalt != null && !hashSalt.isEmpty())
                ? hashSalt + rolloutIndex
                : "rollout";
            hashCalls.add(new HashCall(contextValue, flagKey, actualSalt, rolloutIndex, "rollout", result));
            return result;
        }

        @Override
        protected float calculateVariantHash(String contextValue, String flagKey, String hashSalt) {
            float result = super.calculateVariantHash(contextValue, flagKey, hashSalt);
            // Compute the actual salt used (same logic as parent method)
            String actualSalt = (hashSalt != null && !hashSalt.isEmpty())
                ? hashSalt + "variant"
                : "variant";
            hashCalls.add(new HashCall(contextValue, flagKey, actualSalt, null, "variant", result));
            return result;
        }

        public List<HashCall> getHashCalls() {
            return new ArrayList<>(hashCalls);
        }

        public void clearHashCalls() {
            hashCalls.clear();
        }
    }

    @Before
    public void setUp() {
        config = LocalFlagsConfig.builder()
            .projectToken(TEST_TOKEN)
            .enablePolling(false)
            .build();
        eventSender = new MockEventSender();
    }

    @Override
    protected Object getProvider() {
        return provider;
    }

    // #endregion

    // #region Helper Methods

    /**
     * Creates a test provider with custom HTTP response.
     * The response will be returned when the flags definitions URL is called.
     */
    private TestableLocalFlagsProvider createProviderWithResponse(String jsonResponse) {
        TestableLocalFlagsProvider testProvider = new TestableLocalFlagsProvider(config, SDK_VERSION, eventSender);

        if (jsonResponse != null) {
            // Mock the flags definitions endpoint
            testProvider.setMockResponse("/flags/definitions", jsonResponse);
        } else {
            // Simulate network error by setting exception
            testProvider.setMockException(new IOException("Simulated network error"));
        }

        return testProvider;
    }

    /**
     * Builds a complete flag definition JSON response
     */
    private String buildFlagsResponse(String flagKey, String context, List<Variant> variants,
                                     List<Rollout> rollouts, Map<String, String> testUsers) {
        return buildFlagsResponse(flagKey, context, variants, rollouts, testUsers, null, null);
    }

    /**
     * Builds a complete flag definition JSON response with experiment metadata
     */
    private String buildFlagsResponse(String flagKey, String context, List<Variant> variants,
                                     List<Rollout> rollouts, Map<String, String> testUsers,
                                     String experimentId, Boolean isExperimentActive) {
        // Convert String experimentId to UUID if provided
        UUID experimentUuid = null;
        if (experimentId != null && !experimentId.isEmpty()) {
            try {
                experimentUuid = UUID.fromString(experimentId);
            } catch (IllegalArgumentException e) {
                // If it's not a valid UUID, leave it as null
            }
        }

        // Create FlagDefinition and use shared helper
        FlagDefinition flagDef = new FlagDefinition(flagKey, context, variants, rollouts, testUsers, experimentUuid, isExperimentActive);

        try {
            JSONObject root = new JSONObject();
            JSONArray flagsArray = new JSONArray();
            flagsArray.put(buildFlagJsonObject(flagDef, "flag-1"));
            root.put("flags", flagsArray);
            return root.toString();
        } catch (Exception e) {
            throw new RuntimeException("Failed to build test response", e);
        }
    }

    /**
     * Builds a single flag JSONObject from a FlagDefinition.
     * This is a shared helper used by both buildFlagsResponse and buildMultipleFlagsResponse.
     */
    private JSONObject buildFlagJsonObject(FlagDefinition def, String flagId) {
        JSONObject flag = new JSONObject();
        flag.put("id", flagId);
        flag.put("name", "Test Flag " + def.flagKey);
        flag.put("key", def.flagKey);
        flag.put("status", "active");
        flag.put("project_id", 123);
        flag.put("context", def.context);

        // Add experiment metadata if provided
        if (def.experimentId != null) {
            flag.put("experiment_id", def.experimentId.toString());
        }
        if (def.isExperimentActive != null) {
            flag.put("is_experiment_active", def.isExperimentActive);
        }

        // Add hash_salt if provided
        if (def.hashSalt != null) {
            flag.put("hash_salt", def.hashSalt);
        }

        JSONObject ruleset = new JSONObject();

        // Add variants
        JSONArray variantsArray = new JSONArray();
        for (Variant v : def.variants) {
            JSONObject variantJson = new JSONObject();
            variantJson.put("key", v.getKey());
            variantJson.put("value", v.getValue());
            variantJson.put("is_control", v.isControl());
            variantJson.put("split", v.getSplit());
            variantsArray.put(variantJson);
        }
        ruleset.put("variants", variantsArray);

        // Add rollouts
        JSONArray rolloutsArray = new JSONArray();
        for (Rollout r : def.rollouts) {
            JSONObject rolloutJson = new JSONObject();
            rolloutJson.put("rollout_percentage", r.getRolloutPercentage());
            if (r.hasVariantOverride()) {
                JSONObject variantOverrideObj = new JSONObject();
                variantOverrideObj.put("key", r.getVariantOverride().getKey());
                rolloutJson.put("variant_override", variantOverrideObj);
            }
            if (r.hasLegacyRuntimeEvaluation()) {
                JSONObject runtimeEval = new JSONObject(r.getLegacyRuntimeEvaluationDefinition());
                rolloutJson.put("runtime_evaluation_definition", runtimeEval);
            }
            if (r.hasRuntimeEvaluation()) {
                rolloutJson.put("runtime_evaluation_rule", r.getRuntimeEvaluationRule());
            }
            if (r.hasVariantSplits()) {
                JSONObject variantSplitsObj = new JSONObject(r.getVariantSplits());
                rolloutJson.put("variant_splits", variantSplitsObj);
            }
            rolloutsArray.put(rolloutJson);
        }
        ruleset.put("rollout", rolloutsArray);

        // Add test users
        if (def.testUsers != null && !def.testUsers.isEmpty()) {
            JSONObject testJson = new JSONObject();
            JSONObject usersJson = new JSONObject(def.testUsers);
            testJson.put("users", usersJson);
            ruleset.put("test", testJson);
        }

        flag.put("ruleset", ruleset);
        return flag;
    }

    /**
     * Helper class to build a flag for buildMultipleFlagsResponse
     */
    private static class FlagDefinition {
        String flagKey;
        String context;
        List<Variant> variants;
        List<Rollout> rollouts;
        Map<String, String> testUsers;
        UUID experimentId;
        Boolean isExperimentActive;
        String hashSalt;

        FlagDefinition(String flagKey, String context, List<Variant> variants, List<Rollout> rollouts) {
            this(flagKey, context, variants, rollouts, null, null, null, null);
        }

        FlagDefinition(String flagKey, String context, List<Variant> variants, List<Rollout> rollouts,
                      Map<String, String> testUsers, UUID experimentId, Boolean isExperimentActive) {
            this(flagKey, context, variants, rollouts, testUsers, experimentId, isExperimentActive, null);
        }

        FlagDefinition(String flagKey, String context, List<Variant> variants, List<Rollout> rollouts,
                      Map<String, String> testUsers, UUID experimentId, Boolean isExperimentActive, String hashSalt) {
            this.flagKey = flagKey;
            this.context = context;
            this.variants = variants;
            this.rollouts = rollouts;
            this.testUsers = testUsers;
            this.experimentId = experimentId;
            this.isExperimentActive = isExperimentActive;
            this.hashSalt = hashSalt;
        }
    }

    /**
     * Builds a response with multiple flag definitions
     */
    private String buildMultipleFlagsResponse(List<FlagDefinition> flagDefs) {
        try {
            JSONObject root = new JSONObject();
            JSONArray flagsArray = new JSONArray();

            int flagId = 1;
            for (FlagDefinition def : flagDefs) {
                flagsArray.put(buildFlagJsonObject(def, "flag-" + flagId++));
            }

            root.put("flags", flagsArray);
            return root.toString();
        } catch (Exception e) {
            throw new RuntimeException("Failed to build multiple flags response", e);
        }
    }

    // #endregion

    // #region Fallback Behavior Tests

    @Test
    public void testReturnFallbackWhenNoFlagDefinitionsExist() {
        // Create provider with empty flags response
        String response = "{\"flags\":[]}";
        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();

        Map<String, Object> context = buildContext("user-123");
        String result = provider.getVariantValue("any-flag", "fallback", context);

        assertEquals("fallback", result);
        assertEquals(0, eventSender.getEvents().size());
    }

    @Test
    public void testReturnFallbackWhenFlagDefinitionAPICallFails() {
        // Create provider that will throw IOException
        provider = createProviderWithResponse(null);
        provider.startPollingForDefinitions();

        Map<String, Object> context = buildContext("user-123");
        String result = provider.getVariantValue("test-flag", "fallback", context);

        assertEquals("fallback", result);
        assertEquals(0, eventSender.getEvents().size());
    }

    @Test
    public void testReturnFallbackWhenRequestedFlagDoesNotExist() {
        // Create provider with one flag, but request a different one
        List<Variant> variants = Arrays.asList(new Variant("control", "blue", false, 1.0f));
        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f));
        String response = buildFlagsResponse("existing-flag", "distinct_id", variants, rollouts, null);

        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();

        Map<String, Object> context = buildContext("user-123");
        String result = provider.getVariantValue("non-existent-flag", "fallback", context);

        assertEquals("fallback", result);
        assertEquals(0, eventSender.getEvents().size());
    }

    @Test
    public void testReturnFallbackWhenNoContextProvided() {
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f));
        String response = buildFlagsResponse("test-flag", "distinct_id", variants, rollouts, null);

        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();

        // Empty context - missing required distinct_id
        Map<String, Object> context = new HashMap<>();
        String result = provider.getVariantValue("test-flag", "fallback", context);

        assertEquals("fallback", result);
        assertEquals(0, eventSender.getEvents().size());
    }

    @Test
    public void testReturnFallbackWhenWrongContextKeyProvided() {
        // Flag configured to use "user_id" as context property
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f));
        String response = buildFlagsResponse("test-flag", "user_id", variants, rollouts, null);

        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();

        // Context provides distinct_id but flag needs user_id
        Map<String, Object> context = buildContext("user-123");
        String result = provider.getVariantValue("test-flag", "fallback", context);

        assertEquals("fallback", result);
        assertEquals(0, eventSender.getEvents().size());
    }

    @Test
    public void testReturnFallbackWhenRolloutPercentageIsZero() {
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        List<Rollout> rollouts = Arrays.asList(new Rollout(0.0f)); // 0% rollout
        String response = buildFlagsResponse("test-flag", "distinct_id", variants, rollouts, null);

        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();

        Map<String, Object> context = buildContext("user-123");
        String result = provider.getVariantValue("test-flag", "fallback", context);

        assertEquals("fallback", result);
        assertEquals(0, eventSender.getEvents().size());
    }

    // #endregion
    // #region Test User Configuration Tests

    @Test
    public void testReturnTestUserVariantWhenConfigured() {
        List<Variant> variants = Arrays.asList(
            new Variant("control", "blue", true, 0.5f),
            new Variant("treatment", "red", false, 0.5f)
        );
        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f));

        // Configure test user to always get "treatment" variant
        Map<String, String> testUsers = new HashMap<>();
        testUsers.put("test-user-456", "treatment");

        String response = buildFlagsResponse("test-flag", "distinct_id", variants, rollouts, testUsers);

        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();

        Map<String, Object> context = buildContext("test-user-456");
        String result = provider.getVariantValue("test-flag", "fallback", context);

        assertEquals("red", result);
        assertEquals(1, eventSender.getEvents().size());
        assertEquals("treatment", eventSender.getEvents().get(eventSender.getEvents().size() - 1).properties.getString("Variant name"));
    }

    @Test
    public void testFallbackToNormalEvaluationWhenTestUserVariantIsInvalid() {
        List<Variant> variants = Arrays.asList(
            new Variant("control", "blue", true, 1.0f)
        );
        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f));

        // Configure test user with non-existent variant
        Map<String, String> testUsers = new HashMap<>();
        testUsers.put("test-user-789", "non-existent-variant");

        String response = buildFlagsResponse("test-flag", "distinct_id", variants, rollouts, testUsers);

        provider = createProviderWithResponse(response);

        provider.startPollingForDefinitions();
        Map<String, Object> context = buildContext("test-user-789");
        String result = provider.getVariantValue("test-flag", "fallback", context);

        // Should fall through to normal evaluation and select "control" based on 100% split
        assertEquals("blue", result);
        assertEquals(1, eventSender.getEvents().size());
        assertEquals("control", eventSender.getEvents().get(eventSender.getEvents().size() - 1).properties.getString("Variant name"));
    }

    // #endregion
    // #region Rollout and Distribution Tests

    @Test
    public void testReturnVariantWhenRolloutPercentageIs100() {
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f)); // 100% rollout
        String response = buildFlagsResponse("test-flag", "distinct_id", variants, rollouts, null);

        provider = createProviderWithResponse(response);

        provider.startPollingForDefinitions();
        Map<String, Object> context = buildContext("user-123");
        String result = provider.getVariantValue("test-flag", "fallback", context);

        assertEquals("value-a", result);
        assertEquals(1, eventSender.getEvents().size());
    }

    @Test
    public void testSelectCorrectVariantWith100PercentSplit() {
        List<Variant> variants = Arrays.asList(
            new Variant("variant-a", "value-a", false, 0.0f),
            new Variant("variant-b", "value-b", false, 1.0f), // 100% split
            new Variant("variant-c", "value-c", false, 0.0f)
        );
        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f));
        String response = buildFlagsResponse("test-flag", "distinct_id", variants, rollouts, null);

        provider = createProviderWithResponse(response);

        Map<String, Object> context = buildContext("user-123");
        provider.startPollingForDefinitions();
        String result = provider.getVariantValue("test-flag", "fallback", context);

        assertEquals("value-b", result);
        assertEquals(1, eventSender.getEvents().size());
        assertEquals("variant-b", eventSender.getEvents().get(eventSender.getEvents().size() - 1).properties.getString("Variant name"));
    }

    @Test
    public void testApplyVariantOverrideCorrectly() {
        List<Variant> variants = Arrays.asList(
            new Variant("control", "blue", true, 1.0f),
            new Variant("treatment", "red", false, 0.0f)
        );
        // Rollout with variant override - forces "treatment" regardless of split
        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f, null, new VariantOverride("treatment"), null));
        String response = buildFlagsResponse("test-flag", "distinct_id", variants, rollouts, null);

        provider = createProviderWithResponse(response);

        Map<String, Object> context = buildContext("user-123");
        provider.startPollingForDefinitions();
        String result = provider.getVariantValue("test-flag", "fallback", context);

        assertEquals("red", result);
        assertEquals(1, eventSender.getEvents().size());
        assertEquals("treatment", eventSender.getEvents().get(eventSender.getEvents().size() - 1).properties.getString("Variant name"));
    }

    // #endregion
    // #region Runtime Evaluation Tests

    String variantKey = "premium-variant";
    String variantValue = "gold";
    String flagKey = "test-flag";
    String distinctIdContextKey = "distinct_id";
    String fallbackVariantValue = "fallback";
    Map<String, Object> planEqualsPremium = mapOf(
            "==", 
            listOf(
                mapOf("var", "plan"), // Key
                "premium"              // Value
            )
        );
    Map<String, Object> planEqualsPremiumCaseInsensitive = mapOf(
            "==", 
            listOf(
                mapOf("var", "pLan"), // Key
                "Premium"              // Value
            )
        );
    Map<String, Object> emailContainsGmailCaseInsensitive = mapOf(
            "in", 
            listOf(
                "gmaIl",              // Value
                mapOf("var", "emAil") // Key
            )
        );
    Map<String, Object> planEqualsPremiumAndEmailContainsGmailCaseInsensitive = mapOf(
            "and",
            listOf(
                planEqualsPremiumCaseInsensitive,
                emailContainsGmailCaseInsensitive
            )
        );
    Map<String, Object> springfieldInUrl = mapOf(
            "in",
            listOf(
                "Springfield",
                mapOf("var", "url")
            )
        );
    Map<String, Object> nameInArray = mapOf(
            "in",
            listOf(
                mapOf("var", "name"),
                listOf("a", "b", "c", "all-from-the-ui")
            )
        );
    Map<String, Object> nameAndCountry = mapOf(
            "and",
            listOf(
                mapOf("==", listOf(mapOf("var", "name"), "Johannes")),
                mapOf("==", listOf(mapOf("var", "country"), "Deutschland"))
            )
        );
    Map<String, Object> queriesGreaterThan25 = mapOf(
            ">",
            listOf(
                mapOf("var", "queries_ran"),
                25
            )
        );
    Map<String, Object> invalidRuntimeRule = mapOf(
            "=oops=",
            listOf(
                mapOf("var", "plan"),
                "Premium"
            )
        );

    @Test
    public void testReturnVariantWhenSimpleRuntimeEvaluationConditionsSatisfied() {
        createFlag(toRuntimeRule(planEqualsPremium));

        String result = evaluateFlagsWithRuntimeParameters(mapOf("plan", "premium"));

        assertEquals(variantValue, result);
    }

    @Test
    public void testReturnVariantWhenSimpleRuntimeEvaluationConditionsNotSatisfied() {
        createFlag(toRuntimeRule(planEqualsPremium));

        String result = evaluateFlagsWithRuntimeParameters(mapOf("plan", "free"));

        assertEquals(fallbackVariantValue, result);
    }

    @Test
    public void testReturnVariantWhenSimpleRuntimeEvaluationConditionsSatisfiedCaseInsensitiveParams() {
        createFlag(toRuntimeRule(planEqualsPremium));

        String result = evaluateFlagsWithRuntimeParameters(mapOf("Plan", "prEmiUm"));

        assertEquals(variantValue, result);
    }

    @Test
    public void testReturnVariantWhenSimpleRuntimeEvaluationConditionsSatisfiedCaseInsensitiveRule() {
        createFlag(toRuntimeRule(planEqualsPremiumCaseInsensitive));

        String result = evaluateFlagsWithRuntimeParameters(mapOf("plan", "premium"));

        assertEquals(variantValue, result);
    }

    @Test
    public void testReturnVariantWhenComplexRuntimeEvaluationConditionsSatisfiedCaseInsensitiveRule() {
        createFlag(toRuntimeRule(planEqualsPremiumAndEmailContainsGmailCaseInsensitive));

        String result = evaluateFlagsWithRuntimeParameters(mapOf("plan", "premium", "email", "user@gmail.com"));

        assertEquals(variantValue, result);
    }

    private void createFlag(List<Rollout> rollouts) {
        List<Variant> variants = Arrays.asList(new Variant(variantKey, variantValue, false, 1.0f));
        String response = buildFlagsResponse(flagKey, distinctIdContextKey, variants, rollouts, null);
        provider = createProviderWithResponse(response);
    }

    private String evaluateFlagsWithRuntimeParameters(Map<String, Object> customProps) {
        provider.startPollingForDefinitions();
        Map<String, Object> context = buildContextWithProperties("user-123", customProps);
        String result = provider.getVariantValue(flagKey, fallbackVariantValue, context);
        return result;
    }

    @Test
    public void testReturnVariantWhenLegacyRuntimeEvaluationConditionsSatisfied() {
        Map<String, Object> runtimeEval = mapOf("plan", "premium");
        createFlag(toLegacyRuntimeRule(runtimeEval));

        String result = evaluateFlagsWithRuntimeParameters(mapOf("plan", "premium"));

        assertEquals(variantValue, result);
        assertEquals(1, eventSender.getEvents().size());
    }

    private List<Rollout> toLegacyRuntimeRule(Map<String, Object> runtimeEval) {
        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f, runtimeEval, null, null));
        return rollouts;
    }
    private List<Rollout> toRuntimeRule(Map<String, Object> runtimeEval) {
        JSONObject runtimeRuleJson = new JSONObject(runtimeEval);
        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f, runtimeRuleJson, null, null, null));
        return rollouts;
    }

    @Test
    public void testReturnFallbackWhenLegacyRuntimeEvaluationConditionsNotSatisfied() {
        Map<String, Object> runtimeEval = mapOf("plan", "premium");

        createFlag(toLegacyRuntimeRule(runtimeEval));

        String result = evaluateFlagsWithRuntimeParameters(mapOf("plan", "free"));

        assertEquals(fallbackVariantValue, result);
        assertEquals(0, eventSender.getEvents().size());
    }

    @Test
    public void testReturnFallbackWhenNoRuntimeParametersProvided() {
        createFlag(toRuntimeRule(planEqualsPremium));

        String result = evaluateFlagsWithRuntimeParameters(null);

        assertEquals(fallbackVariantValue, result);
    }

    @Test
    public void testReturnFallbackWhenRuntimeRuleIsInvalid() {
        createFlag(toRuntimeRule(invalidRuntimeRule));

        String result = evaluateFlagsWithRuntimeParameters(mapOf("plan", "Premium"));

        assertEquals(fallbackVariantValue, result);
    }

    @Test
    public void testReturnVariantWhenRuntimeEvaluationWithInOperatorSatisfied() {
        createFlag(toRuntimeRule(springfieldInUrl));

        String result = evaluateFlagsWithRuntimeParameters(mapOf("url", "https://helloworld.com/Springfield/all-about-it"));

        assertEquals(variantValue, result);
    }

    @Test
    public void testReturnFallbackWhenRuntimeEvaluationWithInOperatorNotSatisfied() {
        createFlag(toRuntimeRule(springfieldInUrl));

        String result = evaluateFlagsWithRuntimeParameters(mapOf("url", "https://helloworld.com/Boston/all-about-it"));

        assertEquals(fallbackVariantValue, result);
    }

    @Test
    public void testReturnVariantWhenRuntimeEvaluationWithInOperatorForArraySatisfied() {
        createFlag(toRuntimeRule(nameInArray));

        String result = evaluateFlagsWithRuntimeParameters(mapOf("name", "b"));

        assertEquals(variantValue, result);
    }

    @Test
    public void testReturnFallbackWhenRuntimeEvaluationWithInOperatorForArrayNotSatisfied() {
        createFlag(toRuntimeRule(nameInArray));

        String result = evaluateFlagsWithRuntimeParameters(mapOf("name", "d"));

        assertEquals(fallbackVariantValue, result);
    }

    @Test
    public void testReturnVariantWhenRuntimeEvaluationWithAndOperatorSatisfied() {
        createFlag(toRuntimeRule(nameAndCountry));

        String result = evaluateFlagsWithRuntimeParameters(mapOf("name", "Johannes", "country", "Deutschland"));

        assertEquals(variantValue, result);
    }

    @Test
    public void testReturnFallbackWhenRuntimeEvaluationWithAndOperatorNotSatisfied() {
        createFlag(toRuntimeRule(nameAndCountry));

        String result = evaluateFlagsWithRuntimeParameters(mapOf("name", "Johannes", "country", "USA"));

        assertEquals(fallbackVariantValue, result);
    }

    @Test
    public void testReturnVariantWhenRuntimeEvaluationWithGreaterThanOperatorSatisfied() {
        createFlag(toRuntimeRule(queriesGreaterThan25));

        String result = evaluateFlagsWithRuntimeParameters(mapOf("queries_ran", 27));

        assertEquals(variantValue, result);
    }

    @Test
    public void testReturnFallbackWhenRuntimeEvaluationWithGreaterThanOperatorNotSatisfied() {
        createFlag(toRuntimeRule(queriesGreaterThan25));

        String result = evaluateFlagsWithRuntimeParameters(mapOf("queries_ran", 20));

        assertEquals(fallbackVariantValue, result);
    }

    @Test
    public void testReturnFallbackWhenLegacyRuntimeEvaluationMultipleConditionsNotSatisfied() {
        Map<String, Object> runtimeEval = mapOf("plan", "premium", "region", "US");

        createFlag(toLegacyRuntimeRule(runtimeEval));

        String result = evaluateFlagsWithRuntimeParameters(mapOf("plan", "free", "region", "US"));

        assertEquals(fallbackVariantValue, result);
        assertEquals(0, eventSender.getEvents().size());
    }

    // Custom operator: semver_compare (2026-07-16T00:00:00Z equivalents used below for datetime).
    Map<String, Object> appVersionAtLeast123 = mapOf(
            "semver_compare",
            listOf(
                mapOf("var", "app_version"),
                ">=",
                "1.2.3"
            )
        );

    @Test
    public void testReturnVariantWhenSemverCompareConditionSatisfied() {
        createFlag(toRuntimeRule(appVersionAtLeast123));

        String result = evaluateFlagsWithRuntimeParameters(mapOf("app_version", "1.5.0"));

        assertEquals(variantValue, result);
    }

    @Test
    public void testReturnFallbackWhenSemverCompareConditionNotSatisfied() {
        createFlag(toRuntimeRule(appVersionAtLeast123));

        String result = evaluateFlagsWithRuntimeParameters(mapOf("app_version", "1.0.0"));

        assertEquals(fallbackVariantValue, result);
    }

    @Test
    public void testReturnFallbackWhenSemverCompareValueUnparseable() {
        createFlag(toRuntimeRule(appVersionAtLeast123));

        String result = evaluateFlagsWithRuntimeParameters(mapOf("app_version", "not-a-version"));

        assertEquals(fallbackVariantValue, result);
    }

    // Custom operator: datetime_compare. Targets are epoch milliseconds, matching the UI's format.
    long jul16Ms = 1_784_160_000_000L; // 2026-07-16T00:00:00Z
    Map<String, Object> signupBeforeJul16 = mapOf(
            "datetime_compare",
            listOf(
                mapOf("var", "signup"),
                "<",
                jul16Ms
            )
        );

    @Test
    public void testReturnVariantWhenDatetimeCompareConditionSatisfied() {
        createFlag(toRuntimeRule(signupBeforeJul16));

        String result = evaluateFlagsWithRuntimeParameters(mapOf("signup", "2026-07-15T00:00:00Z"));

        assertEquals(variantValue, result);
    }

    @Test
    public void testReturnFallbackWhenDatetimeCompareNumericSubject() {
        createFlag(toRuntimeRule(signupBeforeJul16));

        String result = evaluateFlagsWithRuntimeParameters(mapOf("signup", 1_784_073_600_000L));

        assertEquals(fallbackVariantValue, result);
    }

    @Test
    public void testReturnFallbackWhenDatetimeCompareConditionNotSatisfied() {
        createFlag(toRuntimeRule(signupBeforeJul16));

        String result = evaluateFlagsWithRuntimeParameters(mapOf("signup", "2026-07-16T00:00:00Z"));

        assertEquals(fallbackVariantValue, result);
    }

    @Test
    public void testReturnFallbackWhenDatetimeCompareValueNotStrictRfc3339() {
        createFlag(toRuntimeRule(signupBeforeJul16));

        String result = evaluateFlagsWithRuntimeParameters(mapOf("signup", "2026-07-15"));

        assertEquals(fallbackVariantValue, result);
    }

    // #endregion
    // #region Exposure Tracking Tests

    @Test
    public void testTrackExposureWhenVariantIsSelected() {
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f));
        String response = buildFlagsResponse(flagKey, distinctIdContextKey, variants, rollouts, null);

        provider = createProviderWithResponse(response);

        Map<String, Object> context = buildContext("user-123");
        provider.startPollingForDefinitions();
        provider.getVariantValue(flagKey, fallbackVariantValue, context);

        assertEquals(1, eventSender.getEvents().size());
        MockEventSender.ExposureEvent event = eventSender.getEvents().get(eventSender.getEvents().size() - 1);
        assertEquals("user-123", event.distinctId);
        assertEquals("$experiment_started", event.eventName);
        assertEquals(flagKey, event.properties.getString("Experiment name"));
        assertEquals("variant-a", event.properties.getString("Variant name"));
        assertEquals("local", event.properties.getString("Flag evaluation mode"));
        assertTrue(event.properties.getLong("Variant fetch latency (ms)") >= 0);
    }

    @Test
    public void testExposureIncludesOpenFeatureProviderPropertyWhenContextMarkerSet() {
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f));
        String response = buildFlagsResponse(flagKey, distinctIdContextKey, variants, rollouts, null);

        provider = createProviderWithResponse(response);

        Map<String, Object> context = buildContext("user-123");
        context.put("$openfeature_provider", true);
        provider.startPollingForDefinitions();
        provider.getVariantValue(flagKey, fallbackVariantValue, context);

        assertEquals(1, eventSender.getEvents().size());
        MockEventSender.ExposureEvent event = eventSender.getEvents().get(eventSender.getEvents().size() - 1);
        assertEquals("variant-a", event.properties.getString("Variant name"));
        assertTrue(event.properties.getBoolean("$openfeature_provider"));
    }

    @Test
    public void testExposureOmitsOpenFeatureProviderPropertyWithoutContextMarker() {
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f));
        String response = buildFlagsResponse(flagKey, distinctIdContextKey, variants, rollouts, null);

        provider = createProviderWithResponse(response);

        Map<String, Object> context = buildContext("user-123");
        provider.startPollingForDefinitions();
        provider.getVariantValue(flagKey, fallbackVariantValue, context);

        assertEquals(1, eventSender.getEvents().size());
        MockEventSender.ExposureEvent event = eventSender.getEvents().get(eventSender.getEvents().size() - 1);
        assertFalse(event.properties.has("$openfeature_provider"));
    }

    @Test
    public void testDoNotTrackExposureWhenReturningFallback() {
        // Empty flags - will return fallback
        String response = "{\"flags\":[]}";
        provider = createProviderWithResponse(response);

        Map<String, Object> context = buildContext("user-123");
        provider.startPollingForDefinitions();
        provider.getVariantValue(flagKey, fallbackVariantValue, context);

        assertEquals(0, eventSender.getEvents().size());
    }

    @Test
    public void testDoNotTrackExposureWhenDistinctIdIsMissing() {
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f));
        String response = buildFlagsResponse(flagKey, distinctIdContextKey, variants, rollouts, null);

        provider = createProviderWithResponse(response);

        // Context without distinct_id
        provider.startPollingForDefinitions();
        Map<String, Object> context = new HashMap<>();
        provider.getVariantValue(flagKey, fallbackVariantValue, context);

        // No exposure should be tracked (and it returns fallback anyway)
        assertEquals(0, eventSender.getEvents().size());
    }

    // SDK-84: when the flag is bucketed on a non-distinct_id key (e.g.,
    // device_id) and the context has that key but not distinct_id, local
    // eval succeeds — but exposure still needs distinct_id to attribute the
    // user. Surface the drop via a warning log instead of silently returning.
    @Test
    public void testWarnsWhenExposureDroppedDueToMissingDistinctId() throws Exception {
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f));
        // Flag is bucketed on device_id, not distinct_id.
        String response = buildFlagsResponse("device-flag", "device_id", variants, rollouts, null);

        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();

        // Capture log records emitted from LocalFlagsProvider.
        java.util.logging.Logger logger = java.util.logging.Logger.getLogger(LocalFlagsProvider.class.getName());
        java.util.List<java.util.logging.LogRecord> records = new java.util.ArrayList<>();
        java.util.logging.Handler handler = new java.util.logging.Handler() {
            public void publish(java.util.logging.LogRecord record) { records.add(record); }
            public void flush() {}
            public void close() {}
        };
        handler.setLevel(java.util.logging.Level.ALL);
        java.util.logging.Level originalLevel = logger.getLevel();
        logger.addHandler(handler);
        logger.setLevel(java.util.logging.Level.ALL);

        try {
            Map<String, Object> context = new HashMap<>();
            context.put("device_id", "device-abc");

            Object result = provider.getVariantValue("device-flag", fallbackVariantValue, context);

            // Eval still succeeds — caller gets the real variant value.
            assertEquals("value-a", result);
            // ...but exposure is dropped because distinct_id is missing.
            assertEquals(0, eventSender.getEvents().size());
            // And we now log a warning so the drop isn't silent. Use a
            // formatter so we can match against the fully-resolved
            // template (the raw LogRecord.getMessage() still contains {0}).
            java.util.logging.SimpleFormatter formatter = new java.util.logging.SimpleFormatter();
            boolean warned = records.stream()
                .filter(r -> r.getLevel().intValue() >= java.util.logging.Level.WARNING.intValue())
                .map(formatter::formatMessage)
                .anyMatch(m -> m.contains("device-flag") && m.contains("distinct_id"));
            assertTrue("expected a warning about the dropped exposure event", warned);
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(originalLevel);
        }
    }

    @Test
    public void testTracksExposureForEmptyDistinctIdWithoutHierarchicalGroups() throws Exception {
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f));
        String response = buildFlagsResponse("device-flag", "device_id", variants, rollouts, null);

        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();

        Map<String, Object> context = new HashMap<>();
        context.put("device_id", "device-abc");
        context.put("distinct_id", "");

        assertEquals("value-a", provider.getVariantValue("device-flag", fallbackVariantValue, context));
        assertEquals(1, eventSender.getEvents().size());
    }

    // #endregion
    // #region Polling Lifecycle Thread Safety (SDK-81)

    // Counts JVM threads named "mixpanel-flags-poller". Each call to
    // startPollingForDefinitions creates one ScheduledExecutorService whose
    // worker thread carries that name; before this fix two concurrent starts
    // would create two of them and leak the first.
    private static int countPollerThreads() {
        int count = 0;
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.isAlive() && "mixpanel-flags-poller".equals(t.getName())) {
                count++;
            }
        }
        return count;
    }

    @Test
    public void testConcurrentStartPollingDoesNotLeakExecutors() throws Exception {
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f));
        String response = buildFlagsResponse(flagKey, distinctIdContextKey, variants, rollouts, null);

        // Use a polling-enabled config so startPollingForDefinitions actually schedules.
        LocalFlagsConfig pollingConfig = LocalFlagsConfig.builder()
            .projectToken(TEST_TOKEN)
            .enablePolling(true)
            .pollingIntervalSeconds(60)
            .build();
        TestableLocalFlagsProvider pollingProvider = new TestableLocalFlagsProvider(pollingConfig, SDK_VERSION, eventSender);
        pollingProvider.setMockResponse("/flags/definitions", response);
        provider = pollingProvider;
        int baselinePollers = countPollerThreads();

        int contenders = 8;
        java.util.concurrent.CountDownLatch ready = new java.util.concurrent.CountDownLatch(contenders);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(contenders);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(contenders);
        try {
            for (int i = 0; i < contenders; i++) {
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                        provider.startPollingForDefinitions();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            ready.await();
            start.countDown();
            assertTrue("contenders should finish", done.await(10, java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            pool.shutdown();
        }

        // Exactly one poller thread should be running regardless of how many
        // callers raced. Without the lock, we'd see N.
        assertEquals(baselinePollers + 1, countPollerThreads());

        provider.stopPollingForDefinitions();
        // And shutdown should clean it up.
        Thread.sleep(100);
        assertEquals(baselinePollers, countPollerThreads());
    }

    @Test
    public void testStartPollingWithNonPositiveIntervalDoesNotWedgeExecutor() throws Exception {
        // Regression: prior to the interval guard, config.pollingIntervalSeconds = 0
        // would allocate pollingExecutor, then scheduleAtFixedRate would throw
        // IllegalArgumentException. The executor stayed assigned, and the
        // idempotency guard blocked every subsequent start attempt.
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f));
        String response = buildFlagsResponse(flagKey, distinctIdContextKey, variants, rollouts, null);

        LocalFlagsConfig badConfig = LocalFlagsConfig.builder()
            .projectToken(TEST_TOKEN)
            .enablePolling(true)
            .pollingIntervalSeconds(0)
            .build();
        TestableLocalFlagsProvider badProvider = new TestableLocalFlagsProvider(badConfig, SDK_VERSION, eventSender);
        badProvider.setMockResponse("/flags/definitions", response);
        int baselinePollers = countPollerThreads();

        badProvider.startPollingForDefinitions();

        // No poller thread was spawned.
        assertEquals(baselinePollers, countPollerThreads());
        // And shutdown is a no-op (no executor to close).
        badProvider.stopPollingForDefinitions();
        assertEquals(baselinePollers, countPollerThreads());
    }

    // #endregion
    // #region Readiness Tests

    @Test
    public void testReturnReadyWhenFlagsAreLoaded() {
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f));
        String response = buildFlagsResponse(flagKey, distinctIdContextKey, variants, rollouts, null);

        provider = createProviderWithResponse(response);

        // Should not be ready before fetching
        assertFalse("Should not be ready before fetching", provider.areFlagsReady());

        // Fetch flag definitions
        provider.startPollingForDefinitions();

        // Should be ready after successful fetch
        assertTrue("Should be ready after successful fetch", provider.areFlagsReady());
    }

    @Test
    public void testReturnReadyWhenEmptyFlagsAreLoaded() {
        String response = "{\"flags\":[]}";

        provider = createProviderWithResponse(response);

        // Should not be ready before fetching
        assertFalse("Should not be ready before fetching", provider.areFlagsReady());

        // Fetch flag definitions
        provider.startPollingForDefinitions();

        // Should be ready even with empty flags
        assertTrue("Should be ready even with empty flags", provider.areFlagsReady());
    }

    // #endregion
    // #region Boolean Convenience Method Tests

    @Test
    public void testIsEnabledReturnsFalseForNonexistentFlag() {
        String response = "{\"flags\":[]}";
        provider = createProviderWithResponse(response);

        Map<String, Object> context = buildContext("user-123");
        provider.startPollingForDefinitions();
        boolean result = provider.isEnabled("non-existent-flag", context);

        assertFalse(result);
    }

    @Test
    public void testIsEnabledReturnsTrueForBooleanTrueVariant() {
        List<Variant> variants = Arrays.asList(new Variant("enabled", true, false, 1.0f));
        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f));
        String response = buildFlagsResponse(flagKey, distinctIdContextKey, variants, rollouts, null);

        provider = createProviderWithResponse(response);

        Map<String, Object> context = buildContext("user-123");
        provider.startPollingForDefinitions();
        boolean result = provider.isEnabled(flagKey, context);

        assertTrue(result);
    }

    // #endregion
    // #region Polling Tests

    @Test
    public void testUseMostRecentPolledFlagDefinitions() throws Exception {
        // Enable polling with very short interval
        config = LocalFlagsConfig.builder()
            .projectToken(TEST_TOKEN)
            .enablePolling(true)
            .pollingIntervalSeconds(1)
            .build();

        // Start with initial flag definition
        List<Variant> variants1 = Arrays.asList(new Variant("variant-old", "old-value", false, 1.0f));
        List<Rollout> rollouts1 = Arrays.asList(new Rollout(1.0f));
        String response1 = buildFlagsResponse(flagKey, distinctIdContextKey, variants1, rollouts1, null);

        provider = new TestableLocalFlagsProvider(config, SDK_VERSION, eventSender);
        provider.setMockResponse("/flags/definitions", response1);
        provider.startPollingForDefinitions();

        Map<String, Object> context = buildContext("user-123");

        // First evaluation should return old value
        String result1 = provider.getVariantValue(flagKey, fallbackVariantValue, context);
        assertEquals("old-value", result1);

        // Simulate a polling update by changing the mock response
        List<Variant> variants2 = Arrays.asList(new Variant("variant-new", "new-value", false, 1.0f));
        List<Rollout> rollouts2 = Arrays.asList(new Rollout(1.0f));
        String response2 = buildFlagsResponse(flagKey, distinctIdContextKey, variants2, rollouts2, null);
        provider.setMockResponse("/flags/definitions", response2);

        // Wait for polling to occur
        Thread.sleep(1500);

        // Second evaluation should return new value after polling update
        String result2 = provider.getVariantValue(flagKey, fallbackVariantValue, context);
        assertEquals("new-value", result2);

        provider.stopPollingForDefinitions();
    }

    @Test
    public void testPollingSurvivesThrowableFromFetch() throws Exception {
        config = LocalFlagsConfig.builder()
            .projectToken(TEST_TOKEN)
            .enablePolling(true)
            .pollingIntervalSeconds(1)
            .build();

        AtomicInteger callCount = new AtomicInteger(0);
        AtomicReference<Throwable> nextThrow = new AtomicReference<>();
        String validResponse = buildFlagsResponse(
            flagKey, distinctIdContextKey,
            Arrays.asList(new Variant("variant", "value", false, 1.0f)),
            Arrays.asList(new Rollout(1.0f)),
            null
        );

        LocalFlagsProvider throwingProvider = new LocalFlagsProvider(config, SDK_VERSION, eventSender) {
            @Override
            protected String httpGet(String urlString) {
                callCount.incrementAndGet();
                Throwable t = nextThrow.getAndSet(null);
                if (t instanceof Error) throw (Error) t;
                if (t instanceof RuntimeException) throw (RuntimeException) t;
                return validResponse;
            }
        };

        try {
            // Initial fetch succeeds (call 1).
            throwingProvider.startPollingForDefinitions();
            assertEquals(1, callCount.get());

            // Arm an Error to escape the next fetch.
            nextThrow.set(new Error("simulated JVM-level failure"));
            // 1s polling interval → wait long enough for two more ticks.
            Thread.sleep(2500);

            // Before the fix, scheduleAtFixedRate would have permanently
            // cancelled the task on the Error and callCount would stop at 2.
            assertTrue(
                "Polling should continue after a Throwable: callCount=" + callCount.get(),
                callCount.get() >= 3
            );
        } finally {
            throwingProvider.stopPollingForDefinitions();
        }
    }

    // #endregion
    // #region getAllVariantsByFlag Tests

    @Test
    public void testGetAllVariantsByFlagReturnsAllSuccessfullySelectedVariants() {
        // Create multiple flags with 100% rollout
        List<FlagDefinition> flags = Arrays.asList(
            new FlagDefinition("flag-1", distinctIdContextKey,
                Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f)),
                Arrays.asList(new Rollout(1.0f))),
            new FlagDefinition("flag-2", distinctIdContextKey,
                Arrays.asList(new Variant("variant-b", "value-b", false, 1.0f)),
                Arrays.asList(new Rollout(1.0f))),
            new FlagDefinition("flag-3", distinctIdContextKey,
                Arrays.asList(new Variant("variant-c", "value-c", false, 1.0f)),
                Arrays.asList(new Rollout(1.0f)))
        );

        String response = buildMultipleFlagsResponse(flags);
        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();

        Map<String, Object> context = buildContext("user-123");
        Map<String, SelectedVariant<Object>> results = provider.getAllVariantsByFlag(context, true);

        assertEquals(3, results.size());
        assertEquals("variant-a", results.get("flag-1").getVariantKey());
        assertEquals("value-a", results.get("flag-1").getVariantValue());
        assertEquals("variant-b", results.get("flag-2").getVariantKey());
        assertEquals("value-b", results.get("flag-2").getVariantValue());
        assertEquals("variant-c", results.get("flag-3").getVariantKey());
        assertEquals("value-c", results.get("flag-3").getVariantValue());
    }

    @Test
    public void testGetAllVariantsByFlagReturnsEmptyMapWhenNoFlagsDefined() {
        String response = "{\"flags\":[]}";
        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();

        Map<String, Object> context = buildContext("user-123");
        Map<String, SelectedVariant<Object>> results = provider.getAllVariantsByFlag(context, true);

        assertNotNull(results);
        assertEquals(0, results.size());
    }

    @Test
    public void testGetAllVariantsByFlagOmitsFallbacks() {
        // Create flags with mixed rollout percentages
        List<FlagDefinition> flags = Arrays.asList(
            new FlagDefinition("flag-success-1", distinctIdContextKey,
                Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f)),
                Arrays.asList(new Rollout(1.0f))),  // 100% rollout - will succeed
            new FlagDefinition("flag-fail-1", distinctIdContextKey,
                Arrays.asList(new Variant("variant-b", "value-b", false, 1.0f)),
                Arrays.asList(new Rollout(0.0f))),  // 0% rollout - will fallback
            new FlagDefinition("flag-success-2", distinctIdContextKey,
                Arrays.asList(new Variant("variant-c", "value-c", false, 1.0f)),
                Arrays.asList(new Rollout(1.0f)))   // 100% rollout - will succeed
        );

        String response = buildMultipleFlagsResponse(flags);
        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();

        Map<String, Object> context = buildContext("user-123");
        Map<String, SelectedVariant<Object>> results = provider.getAllVariantsByFlag(context, true);

        // Should only return the 2 successful variants, keyed by flag
        assertEquals(2, results.size());
        assertTrue(results.containsKey("flag-success-1"));
        assertTrue(results.containsKey("flag-success-2"));
        assertFalse(results.containsKey("flag-fail-1"));
    }

    @SuppressWarnings("deprecation")
    @Test
    public void testDeprecatedGetAllVariantsTracksExposureEventsWhenReportExposureTrue() {
        // Create 3 flags with 100% rollout
        List<FlagDefinition> flags = Arrays.asList(
            new FlagDefinition("flag-1", distinctIdContextKey,
                Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f)),
                Arrays.asList(new Rollout(1.0f))),
            new FlagDefinition("flag-2", distinctIdContextKey,
                Arrays.asList(new Variant("variant-b", "value-b", false, 1.0f)),
                Arrays.asList(new Rollout(1.0f))),
            new FlagDefinition("flag-3", distinctIdContextKey,
                Arrays.asList(new Variant("variant-c", "value-c", false, 1.0f)),
                Arrays.asList(new Rollout(1.0f)))
        );

        String response = buildMultipleFlagsResponse(flags);
        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();

        eventSender.reset();
        Map<String, Object> context = buildContext("user-123");
        List<SelectedVariant<Object>> results = provider.getAllVariants(context, true);

        // Should track 3 exposure events (one for each successful flag)
        assertEquals(3, eventSender.getEvents().size());
        assertEquals(3, results.size());
    }

    @SuppressWarnings("deprecation")
    @Test
    public void testDeprecatedGetAllVariantsDoesNotTrackExposureEventsWhenReportExposureFalse() {
        // Create 3 flags with 100% rollout
        List<FlagDefinition> flags = Arrays.asList(
            new FlagDefinition("flag-1", distinctIdContextKey,
                Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f)),
                Arrays.asList(new Rollout(1.0f))),
            new FlagDefinition("flag-2", distinctIdContextKey,
                Arrays.asList(new Variant("variant-b", "value-b", false, 1.0f)),
                Arrays.asList(new Rollout(1.0f))),
            new FlagDefinition("flag-3", distinctIdContextKey,
                Arrays.asList(new Variant("variant-c", "value-c", false, 1.0f)),
                Arrays.asList(new Rollout(1.0f)))
        );

        String response = buildMultipleFlagsResponse(flags);
        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();

        eventSender.reset();
        Map<String, Object> context = buildContext("user-123");
        List<SelectedVariant<Object>> results = provider.getAllVariants(context, false);

        // Should NOT track any exposure events
        assertEquals(0, eventSender.getEvents().size());

        // But should still return all 3 variants
        assertEquals(3, results.size());
        for (SelectedVariant<Object> variant : results) {
            assertTrue(variant.isSuccess());
        }
    }

    @Test
    public void testGetAllVariantsByFlagReturnsVariantsWithExperimentMetadata() {
        // Create test UUIDs
        UUID experimentId1 = UUID.fromString("123e4567-e89b-12d3-a456-426614174000");
        UUID experimentId2 = UUID.fromString("223e4567-e89b-12d3-a456-426614174001");

        // Create flags with experiment metadata
        List<FlagDefinition> flags = Arrays.asList(
            new FlagDefinition("flag-1", distinctIdContextKey,
                Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f)),
                Arrays.asList(new Rollout(1.0f)),
                null, experimentId1, true),
            new FlagDefinition("flag-2", distinctIdContextKey,
                Arrays.asList(new Variant("variant-b", "value-b", false, 1.0f)),
                Arrays.asList(new Rollout(1.0f)),
                null, experimentId2, false)
        );

        String response = buildMultipleFlagsResponse(flags);
        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();

        Map<String, Object> context = buildContext("user-123");
        Map<String, SelectedVariant<Object>> results = provider.getAllVariantsByFlag(context, true);

        assertEquals(2, results.size());

        SelectedVariant<Object> variantA = results.get("flag-1");
        assertNotNull("flag-1 should be present", variantA);
        assertEquals(experimentId1, variantA.getExperimentId());
        assertEquals(true, variantA.getIsExperimentActive());

        SelectedVariant<Object> variantB = results.get("flag-2");
        assertNotNull("flag-2 should be present", variantB);
        assertEquals(experimentId2, variantB.getExperimentId());
        assertEquals(false, variantB.getIsExperimentActive());
    }

    // #endregion
    // #region isQaTester Calculation Tests

    @Test
    public void testIsQaTesterTrueWhenUserIsInTestUserOverrides() {
        List<Variant> variants = Arrays.asList(
            new Variant("control", "blue", true, 0.5f),
            new Variant("treatment", "red", false, 0.5f)
        );
        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f));

        // Configure test user override
        Map<String, String> testUsers = new HashMap<>();
        testUsers.put("test-user-123", "treatment");

        String response = buildFlagsResponse(flagKey, distinctIdContextKey, variants, rollouts, testUsers);
        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();

        eventSender.reset();
        Map<String, Object> context = buildContext("test-user-123");
        SelectedVariant<String> result = provider.getVariant(flagKey, new SelectedVariant<>(fallbackVariantValue), context, true);

        // Verify variant was selected
        assertTrue(result.isSuccess());
        assertEquals("red", result.getVariantValue());
        assertEquals("treatment", result.getVariantKey());

        // Verify exposure event was tracked with isQaTester=true
        assertEquals(1, eventSender.getEvents().size());
        MockEventSender.ExposureEvent event = eventSender.getEvents().get(eventSender.getEvents().size() - 1);
        assertEquals("test-user-123", event.distinctId);
        assertEquals("$experiment_started", event.eventName);
        assertEquals(flagKey, event.properties.getString("Experiment name"));
        assertEquals("treatment", event.properties.getString("Variant name"));
        assertEquals(Boolean.TRUE, event.properties.getBoolean("$is_qa_tester"));
    }

    @Test
    public void testIsQaTesterFalseWhenUserGoesThroughNormalRollout() {
        List<Variant> variants = Arrays.asList(
            new Variant("control", "blue", true, 1.0f)
        );
        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f));

        // Configure test user overrides for a different user
        Map<String, String> testUsers = new HashMap<>();
        testUsers.put("different-user", "control");

        String response = buildFlagsResponse(flagKey, distinctIdContextKey, variants, rollouts, testUsers);
        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();

        eventSender.reset();
        Map<String, Object> context = buildContext("normal-user-456");
        SelectedVariant<String> result = provider.getVariant(flagKey, new SelectedVariant<>(fallbackVariantValue), context, true);

        // Verify variant was selected via normal rollout
        assertTrue(result.isSuccess());
        assertEquals("blue", result.getVariantValue());
        assertEquals("control", result.getVariantKey());

        // Verify exposure event was tracked with isQaTester=false
        assertEquals(1, eventSender.getEvents().size());
        MockEventSender.ExposureEvent event = eventSender.getEvents().get(eventSender.getEvents().size() - 1);
        assertEquals("normal-user-456", event.distinctId);
        assertEquals("$experiment_started", event.eventName);
        assertEquals(flagKey, event.properties.getString("Experiment name"));
        assertEquals("control", event.properties.getString("Variant name"));
        assertEquals(Boolean.FALSE, event.properties.getBoolean("$is_qa_tester"));
    }

    // #endregion
    // #region Variant Splits Tests

    @Test
    public void testVariantSplitsOverridesFlagLevelSplits() {
        // Flag defines three variants with flag-level splits
        List<Variant> variants = Arrays.asList(
            new Variant("control", "blue", true, 0.34f),    // 34% at flag level
            new Variant("treatment-a", "red", false, 0.33f), // 33% at flag level
            new Variant("treatment-b", "green", false, 0.33f) // 33% at flag level
        );

        // Rollout overrides splits: 100% to treatment-b, 0% to others
        Map<String, Float> variantSplits = new HashMap<>();
        variantSplits.put("control", 0.0f);
        variantSplits.put("treatment-a", 0.0f);
        variantSplits.put("treatment-b", 1.0f);

        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f, null, null, variantSplits));
        String response = buildFlagsResponse(flagKey, distinctIdContextKey, variants, rollouts, null);

        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();

        // Test multiple users - all should get treatment-b due to 100% override
        for (int i = 0; i < 10; i++) {
            Map<String, Object> context = buildContext("user-" + i);
            String result = provider.getVariantValue(flagKey, fallbackVariantValue, context);
            assertEquals("All users should get treatment-b due to 100% variant split override",
                "green", result);
        }
    }

    @Test
    public void testVariantOverrideTakesPrecedenceOverVariantSplits() {
        // Flag defines variants with flag-level splits
        List<Variant> variants = Arrays.asList(
            new Variant("control", "blue", true, 0.5f),
            new Variant("treatment", "red", false, 0.5f)
        );

        // Rollout has both variant_override AND variant_splits
        // variant_override should take precedence
        Map<String, Float> variantSplits = new HashMap<>();
        variantSplits.put("control", 1.0f); // 100% to control via splits
        variantSplits.put("treatment", 0.0f);

        VariantOverride variantOverride = new VariantOverride("treatment"); // But override forces treatment

        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f, null, variantOverride, variantSplits));
        String response = buildFlagsResponse(flagKey, distinctIdContextKey, variants, rollouts, null);

        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();

        // Test multiple users - all should get treatment due to variant_override
        for (int i = 0; i < 10; i++) {
            Map<String, Object> context = buildContext("user-" + i);
            String result = provider.getVariantValue(flagKey, fallbackVariantValue, context);
            assertEquals("variant_override should take precedence over variant_splits",
                "red", result);
        }
    }

    @Test
    public void testNoVariantSplitsUsesDefaultBehavior() {
        // Flag defines variants with flag-level splits
        List<Variant> variants = Arrays.asList(
            new Variant("control", "blue", true, 0.0f),
            new Variant("treatment", "red", false, 1.0f) // 100% at flag level
        );

        // Rollout without variant_splits (null)
        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f, null, null, null));
        String response = buildFlagsResponse(flagKey, distinctIdContextKey, variants, rollouts, null);

        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();

        // Test multiple users - all should get treatment based on flag-level splits
        for (int i = 0; i < 10; i++) {
            Map<String, Object> context = buildContext("user-" + i);
            String result = provider.getVariantValue(flagKey, fallbackVariantValue, context);
            assertEquals("Should use flag-level splits when no variant_splits in rollout",
                "red", result);
        }
    }

    // #region Hash Salt Tests

    @Test
    public void testHashSaltIsUsedForRolloutCalculation() {
        // Create a flag with hash_salt
        List<Variant> variants = Arrays.asList(
            new Variant("control", false, true, 0.5f),
            new Variant("treatment", true, false, 0.5f)
        );

        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f, null, null, null)); // 100% rollout

        // Create flag definition with hash_salt
        String hashSalt = "abc123def456abc123def456abc12345"; // 32-char hex string
        FlagDefinition flagDef = new FlagDefinition(flagKey, distinctIdContextKey, variants, rollouts, null, null, null, hashSalt);

        JSONObject root = new JSONObject();
        JSONArray flagsArray = new JSONArray();
        flagsArray.put(buildFlagJsonObject(flagDef, "flag-1"));
        root.put("flags", flagsArray);
        String response = root.toString();

        TestableHashingLocalFlagsProvider hashingProvider = new TestableHashingLocalFlagsProvider(config, SDK_VERSION, eventSender);
        hashingProvider.setMockResponse("/flags/definitions", response);
        hashingProvider.startPollingForDefinitions();

        // Evaluate the flag
        Map<String, Object> context = buildContext("user-123");
        hashingProvider.getVariantValue(flagKey, fallbackVariantValue, context);

        // Verify hash calls
        List<TestableHashingLocalFlagsProvider.HashCall> hashCalls = hashingProvider.getHashCalls();
        assertFalse("Should have made hash calls", hashCalls.isEmpty());

        // Find the rollout hash call
        TestableHashingLocalFlagsProvider.HashCall rolloutHashCall = null;
        for (TestableHashingLocalFlagsProvider.HashCall call : hashCalls) {
            if ("rollout".equals(call.type)) {
                rolloutHashCall = call;
                break;
            }
        }

        assertNotNull("Should have called calculateRolloutHash", rolloutHashCall);
        assertEquals("Context value should be user-123", "user-123", rolloutHashCall.contextValue);
        assertEquals("Flag key should be test-flag", flagKey, rolloutHashCall.flagKey);
        assertEquals("Hash salt should include rollout index 0", hashSalt + "0", rolloutHashCall.hashSalt);
        assertEquals("Rollout index should be 0", Integer.valueOf(0), rolloutHashCall.rolloutIndex);
    }

    @Test
    public void testHashSaltIsUsedForVariantCalculation() {
        // Create a flag with hash_salt
        List<Variant> variants = Arrays.asList(
            new Variant("control", "blue", true, 0.5f),
            new Variant("treatment", "red", false, 0.5f)
        );

        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f, null, null, null)); // 100% rollout

        // Create flag definition with hash_salt
        String hashSalt = "def789abc012def789abc012def78901"; // 32-char hex string
        FlagDefinition flagDef = new FlagDefinition(flagKey, distinctIdContextKey, variants, rollouts, null, null, null, hashSalt);

        JSONObject root = new JSONObject();
        JSONArray flagsArray = new JSONArray();
        flagsArray.put(buildFlagJsonObject(flagDef, "flag-1"));
        root.put("flags", flagsArray);
        String response = root.toString();

        TestableHashingLocalFlagsProvider hashingProvider = new TestableHashingLocalFlagsProvider(config, SDK_VERSION, eventSender);
        hashingProvider.setMockResponse("/flags/definitions", response);
        hashingProvider.startPollingForDefinitions();

        // Evaluate the flag
        Map<String, Object> context = buildContext("user-456");
        hashingProvider.getVariantValue(flagKey, fallbackVariantValue, context);

        // Verify hash calls
        List<TestableHashingLocalFlagsProvider.HashCall> hashCalls = hashingProvider.getHashCalls();

        // Find the variant hash call
        TestableHashingLocalFlagsProvider.HashCall variantHashCall = null;
        for (TestableHashingLocalFlagsProvider.HashCall call : hashCalls) {
            if ("variant".equals(call.type)) {
                variantHashCall = call;
                break;
            }
        }

        assertNotNull("Should have called calculateVariantHash", variantHashCall);
        assertEquals("Context value should be user-456", "user-456", variantHashCall.contextValue);
        assertEquals("Flag key should be test-flag", flagKey, variantHashCall.flagKey);
        assertEquals("Hash salt should include 'variant'", hashSalt + "variant", variantHashCall.hashSalt);
        assertNull("Rollout index should be null for variant hash", variantHashCall.rolloutIndex);
    }

    @Test
    public void testMultipleRolloutsWithHashSaltUseDifferentHashes() {
        // Create a flag with hash_salt and multiple rollouts
        List<Variant> variants = Arrays.asList(
            new Variant("control", false, true, 0.5f),
            new Variant("treatment", true, false, 0.5f)
        );

        // First rollout: 0% (will be evaluated but not match, forcing evaluation of second)
        // Second rollout: 100% (will be evaluated and match)
        List<Rollout> rollouts = Arrays.asList(
            new Rollout(0.0f, null, null, null),  // 0% - evaluated but doesn't match
            new Rollout(1.0f, null, null, null)   // 100% - evaluated and matches
        );

        // Create flag definition with hash_salt
        String hashSalt = "012345678901234567890123456789ab"; // 32-char hex string
        FlagDefinition flagDef = new FlagDefinition(flagKey, distinctIdContextKey, variants, rollouts, null, null, null, hashSalt);

        JSONObject root = new JSONObject();
        JSONArray flagsArray = new JSONArray();
        flagsArray.put(buildFlagJsonObject(flagDef, "flag-1"));
        root.put("flags", flagsArray);
        String response = root.toString();

        TestableHashingLocalFlagsProvider hashingProvider = new TestableHashingLocalFlagsProvider(config, SDK_VERSION, eventSender);
        hashingProvider.setMockResponse("/flags/definitions", response);
        hashingProvider.startPollingForDefinitions();

        // Evaluate the flag
        Map<String, Object> context = buildContext("user-789");
        hashingProvider.getVariantValue(flagKey, fallbackVariantValue, context);

        // Verify hash calls - should have 2 rollout hash calls with indices 0 and 1
        List<TestableHashingLocalFlagsProvider.HashCall> hashCalls = hashingProvider.getHashCalls();

        // Find all rollout hash calls
        List<TestableHashingLocalFlagsProvider.HashCall> rolloutCalls = new ArrayList<>();
        for (TestableHashingLocalFlagsProvider.HashCall call : hashCalls) {
            if ("rollout".equals(call.type)) {
                rolloutCalls.add(call);
            }
        }

        // Should have evaluated both rollouts
        assertEquals("Should have made 2 rollout hash calls", 2, rolloutCalls.size());

        // Verify the first rollout hash call uses index 0
        TestableHashingLocalFlagsProvider.HashCall firstRolloutCall = rolloutCalls.get(0);
        assertEquals("First rollout should use index 0", Integer.valueOf(0), firstRolloutCall.rolloutIndex);
        assertEquals("First rollout hash salt should be hashSalt + 0", hashSalt + "0", firstRolloutCall.hashSalt);

        // Verify the second rollout hash call uses index 1
        TestableHashingLocalFlagsProvider.HashCall secondRolloutCall = rolloutCalls.get(1);
        assertEquals("Second rollout should use index 1", Integer.valueOf(1), secondRolloutCall.rolloutIndex);
        assertEquals("Second rollout hash salt should be hashSalt + 1", hashSalt + "1", secondRolloutCall.hashSalt);
    }

    @Test
    public void testLegacyFlagsWithoutHashSaltUseRolloutSalt() {
        // Create a flag WITHOUT hash_salt (legacy behavior)
        List<Variant> variants = Arrays.asList(
            new Variant("control", false, true, 0.5f),
            new Variant("treatment", true, false, 0.5f)
        );

        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f, null, null, null)); // 100% rollout

        // Create flag definition WITHOUT hash_salt (null)
        FlagDefinition flagDef = new FlagDefinition(flagKey, distinctIdContextKey, variants, rollouts, null, null, null, null);

        JSONObject root = new JSONObject();
        JSONArray flagsArray = new JSONArray();
        flagsArray.put(buildFlagJsonObject(flagDef, "flag-1"));
        root.put("flags", flagsArray);
        String response = root.toString();

        TestableHashingLocalFlagsProvider hashingProvider = new TestableHashingLocalFlagsProvider(config, SDK_VERSION, eventSender);
        hashingProvider.setMockResponse("/flags/definitions", response);
        hashingProvider.startPollingForDefinitions();

        // Evaluate the flag
        Map<String, Object> context = buildContext("user-legacy");
        hashingProvider.getVariantValue(flagKey, fallbackVariantValue, context);

        // Verify hash calls use legacy "rollout" salt
        List<TestableHashingLocalFlagsProvider.HashCall> hashCalls = hashingProvider.getHashCalls();

        // Find rollout hash call
        TestableHashingLocalFlagsProvider.HashCall rolloutHashCall = null;
        for (TestableHashingLocalFlagsProvider.HashCall call : hashCalls) {
            if ("rollout".equals(call.type)) {
                rolloutHashCall = call;
                break;
            }
        }

        assertNotNull("Should have called calculateRolloutHash", rolloutHashCall);
        assertEquals("Legacy rollout hash should use 'rollout' salt", "rollout", rolloutHashCall.hashSalt);
    }

    @Test
    public void testLegacyFlagsWithoutHashSaltUseVariantSalt() {
        // Create a flag WITHOUT hash_salt (legacy behavior)
        List<Variant> variants = Arrays.asList(
            new Variant("control", "blue", true, 0.5f),
            new Variant("treatment", "red", false, 0.5f)
        );

        List<Rollout> rollouts = Arrays.asList(new Rollout(1.0f, null, null, null)); // 100% rollout

        // Create flag definition WITHOUT hash_salt (null)
        FlagDefinition flagDef = new FlagDefinition(flagKey, distinctIdContextKey, variants, rollouts, null, null, null, null);

        JSONObject root = new JSONObject();
        JSONArray flagsArray = new JSONArray();
        flagsArray.put(buildFlagJsonObject(flagDef, "flag-1"));
        root.put("flags", flagsArray);
        String response = root.toString();

        TestableHashingLocalFlagsProvider hashingProvider = new TestableHashingLocalFlagsProvider(config, SDK_VERSION, eventSender);
        hashingProvider.setMockResponse("/flags/definitions", response);
        hashingProvider.startPollingForDefinitions();

        // Evaluate the flag
        Map<String, Object> context = buildContext("user-legacy-variant");
        hashingProvider.getVariantValue(flagKey, fallbackVariantValue, context);

        // Verify hash calls use legacy "variant" salt
        List<TestableHashingLocalFlagsProvider.HashCall> hashCalls = hashingProvider.getHashCalls();

        // Find variant hash call
        TestableHashingLocalFlagsProvider.HashCall variantHashCall = null;
        for (TestableHashingLocalFlagsProvider.HashCall call : hashCalls) {
            if ("variant".equals(call.type)) {
                variantHashCall = call;
                break;
            }
        }

        assertNotNull("Should have called calculateVariantHash", variantHashCall);
        assertEquals("Legacy variant hash should use 'variant' salt", "variant", variantHashCall.hashSalt);
    }

    // #endregion

    // #region Multi-Experiment Flag Tests

    private static final String MULTI_EXPERIMENT_FLAG_KEY = "checkout";
    private static final String MULTI_EXPERIMENT_HASH_SALT = "salt1";
    // Allocation buckets for MULTI_EXPERIMENT_FLAG_KEY with MULTI_EXPERIMENT_HASH_SALT.
    private static final String DISTINCT_ID_IN_BUCKET_9 = "user23";
    private static final String DISTINCT_ID_IN_BUCKET_62 = "user848";
    private static final String FIRST_EXPERIMENT_ID = "00000000-0000-4000-8000-000000000001";
    private static final String SECOND_EXPERIMENT_ID = "00000000-0000-4000-8000-000000000002";
    private static final String FLAG_LEVEL_EXPERIMENT_ID = "00000000-0000-4000-8000-0000000000ff";

    private JSONObject experimentEntry(String experimentId, String experimentStatus, int[]... allocation) {
        JSONArray allocationJson = new JSONArray();
        for (int[] range : allocation) {
            allocationJson.put(new JSONObject().put("start", range[0]).put("end", range[1]));
        }
        return new JSONObject()
            .put("type", "experiment")
            .put("experiment_id", experimentId)
            .put("experiment_status", experimentStatus)
            .put("is_experiment_active", "active".equals(experimentStatus))
            .put("allocation", allocationJson)
            .put("rollout_percentage", 0)
            .put("variant_splits", new JSONObject().put("control", 0.5).put("treatment", 0.5));
    }

    private JSONObject multiExperimentFlag(String hashSalt, JSONObject... rollout) {
        JSONArray variants = new JSONArray()
            .put(new JSONObject().put("key", "control").put("value", "control").put("is_control", true))
            .put(new JSONObject().put("key", "treatment").put("value", "treatment").put("is_control", false));
        JSONObject flag = new JSONObject()
            .put("id", "multi-experiment-1")
            .put("project_id", 31)
            .put("name", "Checkout")
            .put("key", MULTI_EXPERIMENT_FLAG_KEY)
            .put("status", "enabled")
            .put("context", "distinct_id")
            .put("ruleset", new JSONObject().put("variants", variants).put("rollout", new JSONArray(rollout)));
        if (hashSalt != null) {
            flag.put("hash_salt", hashSalt);
        }
        return flag;
    }

    private SelectedVariant<String> getMultiExperimentVariant(JSONObject flag, Map<String, Object> context) {
        String response = new JSONObject().put("flags", new JSONArray().put(flag)).toString();
        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();
        return provider.getVariant(MULTI_EXPERIMENT_FLAG_KEY, new SelectedVariant<>(fallbackVariantValue), context, true);
    }

    @Test
    public void testRolloutAllocationRangesAreHalfOpen() {
        Rollout rollout = new Rollout(0.0f, null, null, null, null, "experiment", null, null, "active", true,
            Arrays.asList(new AllocationRange(0, 10), new AllocationRange(40, 50)));

        assertTrue(rollout.isExperiment());
        assertTrue(rollout.allocationContains(0));
        assertTrue(rollout.allocationContains(45));
        assertFalse(rollout.allocationContains(10));
        assertFalse(rollout.allocationContains(50));
    }

    @Test
    public void testMultiExperimentFlagSkipsDraftExperiment() {
        JSONObject flag = multiExperimentFlag(MULTI_EXPERIMENT_HASH_SALT,
            experimentEntry(FIRST_EXPERIMENT_ID, "draft", new int[] {0, 40}));

        SelectedVariant<String> result = getMultiExperimentVariant(flag, buildContext(DISTINCT_ID_IN_BUCKET_9));

        assertTrue(result.isFallback());
        assertEquals(fallbackVariantValue, result.getVariantValue());
        assertEquals(0, eventSender.getEvents().size());
    }

    @Test
    public void testMultiExperimentFlagWithoutHashSaltServesFallback() {
        JSONObject flag = multiExperimentFlag(null,
            experimentEntry(FIRST_EXPERIMENT_ID, "active", new int[] {0, 100}));

        SelectedVariant<String> result = getMultiExperimentVariant(flag, buildContext(DISTINCT_ID_IN_BUCKET_9));

        assertTrue(result.isFallback());
        assertEquals(fallbackVariantValue, result.getVariantValue());
    }

    @Test
    public void testMultiExperimentFlagDoesNotFallThroughWhenRuntimeRuleFails() {
        JSONObject proOnlyEntry = experimentEntry(FIRST_EXPERIMENT_ID, "active", new int[] {0, 50})
            .put("runtime_evaluation_rule", new JSONObject("{\"==\": [{\"var\": \"plan\"}, \"pro\"]}"));
        JSONObject flag = multiExperimentFlag(MULTI_EXPERIMENT_HASH_SALT,
            proOnlyEntry,
            experimentEntry(SECOND_EXPERIMENT_ID, "active", new int[] {50, 100}));

        SelectedVariant<String> withMatchingPlan = getMultiExperimentVariant(flag,
            buildContextWithProperties(DISTINCT_ID_IN_BUCKET_9, mapOf("plan", (Object) "pro")));
        SelectedVariant<String> withOtherPlan = getMultiExperimentVariant(flag,
            buildContextWithProperties(DISTINCT_ID_IN_BUCKET_9, mapOf("plan", (Object) "free")));

        assertTrue(withMatchingPlan.isSuccess());
        assertEquals(UUID.fromString(FIRST_EXPERIMENT_ID), withMatchingPlan.getExperimentId());
        assertTrue(withOtherPlan.isFallback());
        assertEquals(fallbackVariantValue, withOtherPlan.getVariantValue());
    }

    @Test
    public void testMultiExperimentFlagTracksExposureWithExperimentEntryAttribution() {
        JSONObject concludedEntry = experimentEntry(SECOND_EXPERIMENT_ID, "concluded", new int[] {40, 65});
        concludedEntry.remove("is_experiment_active");
        JSONObject flag = multiExperimentFlag(MULTI_EXPERIMENT_HASH_SALT,
            experimentEntry(FIRST_EXPERIMENT_ID, "active", new int[] {0, 40}),
            concludedEntry)
            .put("experiment_id", FLAG_LEVEL_EXPERIMENT_ID)
            .put("is_experiment_active", true);

        SelectedVariant<String> result = getMultiExperimentVariant(flag, buildContext(DISTINCT_ID_IN_BUCKET_62));

        assertTrue(result.isSuccess());
        assertEquals(UUID.fromString(SECOND_EXPERIMENT_ID), result.getExperimentId());
        assertEquals(Boolean.FALSE, result.getIsExperimentActive());
        assertEquals(1, eventSender.getEvents().size());
        JSONObject exposureProperties = eventSender.getEvents().get(0).properties;
        assertEquals(SECOND_EXPERIMENT_ID, exposureProperties.getString("$experiment_id"));
        assertFalse(exposureProperties.getBoolean("$is_experiment_active"));
    }

    @Test
    public void testMultiExperimentFlagVariantOverrideUsesExperimentEntryAttribution() {
        JSONObject shippedEntry = experimentEntry(FIRST_EXPERIMENT_ID, "concluded", new int[] {0, 100})
            .put("variant_override", new JSONObject().put("key", "treatment"));
        JSONObject flag = multiExperimentFlag(MULTI_EXPERIMENT_HASH_SALT, shippedEntry)
            .put("experiment_id", FLAG_LEVEL_EXPERIMENT_ID)
            .put("is_experiment_active", true);

        SelectedVariant<String> result = getMultiExperimentVariant(flag, buildContext(DISTINCT_ID_IN_BUCKET_9));

        assertEquals("treatment", result.getVariantKey());
        assertEquals(UUID.fromString(FIRST_EXPERIMENT_ID), result.getExperimentId());
        assertEquals(Boolean.FALSE, result.getIsExperimentActive());
        JSONObject exposureProperties = eventSender.getEvents().get(0).properties;
        assertEquals(FIRST_EXPERIMENT_ID, exposureProperties.getString("$experiment_id"));
        assertFalse(exposureProperties.getBoolean("$is_experiment_active"));
    }

    @Test
    public void testMultiExperimentFlagVariantDependsOnExperimentId() {
        // Same subject, flag, salt and allocation: only the experiment_id differs,
        // and it is part of the variant hash input.
        JSONObject firstExperimentFlag = multiExperimentFlag(MULTI_EXPERIMENT_HASH_SALT,
            experimentEntry(FIRST_EXPERIMENT_ID, "active", new int[] {0, 100}));
        JSONObject secondExperimentFlag = multiExperimentFlag(MULTI_EXPERIMENT_HASH_SALT,
            experimentEntry(SECOND_EXPERIMENT_ID, "active", new int[] {0, 100}));

        SelectedVariant<String> firstExperimentVariant =
            getMultiExperimentVariant(firstExperimentFlag, buildContext("user123"));
        SelectedVariant<String> secondExperimentVariant =
            getMultiExperimentVariant(secondExperimentFlag, buildContext("user123"));

        assertEquals("treatment", firstExperimentVariant.getVariantKey());
        assertEquals("control", secondExperimentVariant.getVariantKey());
    }

    // #endregion

    // #endregion

    // #region Hierarchical Groups

    private void useHierarchicalGroupsConfig() {
        config = LocalFlagsConfig.builder()
            .projectToken(TEST_TOKEN)
            .enablePolling(false)
            .hierarchicalGroups(true)
            .build();
    }

    private Map<String, Object> hierarchicalContext(String userId, String companyId) {
        Map<String, Object> context = new HashMap<>();
        context.put("$user_id", userId);
        context.put("$company_id", companyId);
        return context;
    }

    private String hashedContextValue(TestableHashingLocalFlagsProvider hashingProvider) {
        for (TestableHashingLocalFlagsProvider.HashCall call : hashingProvider.getHashCalls()) {
            if ("rollout".equals(call.type)) {
                return call.contextValue;
            }
        }
        return null;
    }

    @Test
    public void testHierarchicalContextWithoutDistinctIdCannotEvaluateLocally() {
        // Mixpanel derives a hierarchical distinct id service side, so a context carrying only
        // $user_id and $company_id has nothing for a distinct_id keyed flag to hash on.
        useHierarchicalGroupsConfig();
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        String response = buildFlagsResponse(flagKey, distinctIdContextKey, variants, Arrays.asList(new Rollout(1.0f)), null);

        TestableHashingLocalFlagsProvider hashingProvider = new TestableHashingLocalFlagsProvider(config, SDK_VERSION, eventSender);
        hashingProvider.setMockResponse("/flags/definitions", response);
        hashingProvider.startPollingForDefinitions();

        Object result = hashingProvider.getVariantValue(flagKey, fallbackVariantValue, hierarchicalContext("user-123", "acme"));

        assertEquals(fallbackVariantValue, result);
        assertNull(hashedContextValue(hashingProvider));
    }

    private String buildTemplatedFlagsResponse(String flagKey, String context, List<Variant> variants,
                                               Map<String, String> testUsers, String contextValueTemplate) {
        return buildFlagsResponse(flagKey, context, variants, Arrays.asList(new Rollout(1.0f)), testUsers)
                .replace("\"context\":", "\"context_value_template\":" + JSONObject.quote(contextValueTemplate) + ",\"context\":");
    }

    /** The evaluation context from the spec's examples. */
    private Map<String, Object> specContext() {
        Map<String, Object> context = new HashMap<>();
        context.put("distinct_id", "user_123");
        context.put("device_id", "device_abc");
        context.put("$user_id", "user_123");
        context.put("$company_id", "company_123");
        context.put("department", "finance");
        return context;
    }

    private String hashedAssignmentKey(String response, Map<String, Object> context) {
        TestableHashingLocalFlagsProvider hashingProvider = new TestableHashingLocalFlagsProvider(config, SDK_VERSION, eventSender);
        hashingProvider.setMockResponse("/flags/definitions", response);
        hashingProvider.startPollingForDefinitions();
        assertEquals("value-a", hashingProvider.getVariantValue(flagKey, fallbackVariantValue, context));
        return hashedContextValue(hashingProvider);
    }

    private String hashedTemplatedAssignmentKey(String contextKey, String template, Map<String, Object> context) {
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        return hashedAssignmentKey(buildTemplatedFlagsResponse(flagKey, contextKey, variants, null, template), context);
    }

    @Test
    public void testContextValueTemplateForDistinctIdFlag() {
        useHierarchicalGroupsConfig();
        assertEquals("$company:company_123|$user:user_123",
                hashedTemplatedAssignmentKey("distinct_id", "$company:{$company_id}|$user:{$user_id}", specContext()));
    }

    @Test
    public void testContextValueTemplateForDeviceIdFlag() {
        useHierarchicalGroupsConfig();
        assertEquals("device_abc",
                hashedTemplatedAssignmentKey("device_id", "{device_id}", specContext()));
    }

    @Test
    public void testContextValueTemplateForUserIdFlag() {
        useHierarchicalGroupsConfig();
        assertEquals("$company:company_123|$user:user_123",
                hashedTemplatedAssignmentKey("$user_id", "$company:{$company_id}|$user:{$user_id}", specContext()));
    }

    @Test
    public void testContextValueTemplateForCompanyIdFlag() {
        useHierarchicalGroupsConfig();
        assertEquals("$company:company_123",
                hashedTemplatedAssignmentKey("$company_id", "$company:{$company_id}", specContext()));
    }

    @Test
    public void testContextValueTemplateForGroupFlag() {
        useHierarchicalGroupsConfig();
        assertEquals("$company:company_123|department:finance",
                hashedTemplatedAssignmentKey("department", "$company:{$company_id}|department:{department}", specContext()));
    }

    @Test
    public void testContextValueTemplateKeepsLiteralTextOutsideBraces() {
        useHierarchicalGroupsConfig();
        assertEquals("org=company_123;dept=finance!",
                hashedTemplatedAssignmentKey("department", "org={$company_id};dept={department}!", specContext()));
    }

    @Test
    public void testMissingPlaceholderFallsBackToRawContextValue() {
        useHierarchicalGroupsConfig();
        Map<String, Object> context = specContext();
        context.remove("$company_id");

        assertEquals("finance",
                hashedTemplatedAssignmentKey("department", "$company:{$company_id}|department:{department}", context));
        assertEquals("user_123",
                hashedTemplatedAssignmentKey("distinct_id", "$company:{$company_id}|$user:{$user_id}", context));
    }

    @Test
    public void testNullPlaceholderValueFallsBackToRawContextValue() {
        useHierarchicalGroupsConfig();
        Map<String, Object> context = specContext();
        context.put("$company_id", null);

        assertEquals("finance",
                hashedTemplatedAssignmentKey("department", "$company:{$company_id}|department:{department}", context));
    }

    @Test
    public void testEmptyPlaceholderValueFallsBackToRawContextValue() {
        useHierarchicalGroupsConfig();
        Map<String, Object> context = specContext();
        context.put("$company_id", "");

        assertEquals("finance",
                hashedTemplatedAssignmentKey("department", "$company:{$company_id}|department:{department}", context));
    }

    @Test
    public void testNonStringPlaceholderValueFallsBackToRawContextValue() {
        useHierarchicalGroupsConfig();
        Map<String, Object> context = specContext();
        context.put("$company_id", 123);
        assertEquals("finance",
                hashedTemplatedAssignmentKey("department", "$company:{$company_id}|department:{department}", context));

        context.put("$company_id", "company_123");
        context.put("department", 42);
        assertEquals("42",
                hashedTemplatedAssignmentKey("department", "$company:{$company_id}|department:{department}", context));
    }

    @Test
    public void testNoTemplateFallsBackToRawContextValue() {
        useHierarchicalGroupsConfig();
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        String response = buildFlagsResponse(flagKey, "department", variants, Arrays.asList(new Rollout(1.0f)), null);

        assertEquals("finance", hashedAssignmentKey(response, specContext()));
    }

    @Test
    public void testMissingPlaceholderAndMissingRawValueReturnsFallback() {
        useHierarchicalGroupsConfig();
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        String response = buildTemplatedFlagsResponse(flagKey, "department", variants, null,
                "$company:{$company_id}|department:{department}");

        TestableHashingLocalFlagsProvider hashingProvider = new TestableHashingLocalFlagsProvider(config, SDK_VERSION, eventSender);
        hashingProvider.setMockResponse("/flags/definitions", response);
        hashingProvider.startPollingForDefinitions();
        Map<String, Object> context = specContext();
        context.remove("department");
        SelectedVariant<String> result = hashingProvider.getVariant(flagKey, new SelectedVariant<>(fallbackVariantValue), context, true);

        assertEquals(fallbackVariantValue, result.getVariantValue());
        assertEquals(Source.Fallback.Reason.MISSING_CONTEXT_KEY, ((Source.Fallback) result.getSource()).reason);
        assertNull(hashedContextValue(hashingProvider));
    }

    @Test
    public void testTestUserOverrideUsesResolvedKeyForDistinctIdFlag() {
        useHierarchicalGroupsConfig();
        List<Variant> variants = Arrays.asList(
            new Variant("control", "control-value", false, 1.0f),
            new Variant("treatment", "treatment-value", false, 0.0f)
        );
        Map<String, String> resolvedKeyUsers = new HashMap<>();
        resolvedKeyUsers.put("$company:company_123|$user:user_123", "treatment");
        provider = createProviderWithResponse(buildTemplatedFlagsResponse(flagKey, "distinct_id", variants, resolvedKeyUsers,
                "$company:{$company_id}|$user:{$user_id}"));
        provider.startPollingForDefinitions();
        assertEquals("treatment-value", provider.getVariantValue(flagKey, fallbackVariantValue, specContext()));

        // The raw distinct_id is not the override key once the template resolves.
        Map<String, String> rawKeyUsers = new HashMap<>();
        rawKeyUsers.put("user_123", "treatment");
        provider = createProviderWithResponse(buildTemplatedFlagsResponse(flagKey, "distinct_id", variants, rawKeyUsers,
                "$company:{$company_id}|$user:{$user_id}"));
        provider.startPollingForDefinitions();
        assertEquals("control-value", provider.getVariantValue(flagKey, fallbackVariantValue, specContext()));
    }

    private String testUserVariant(String contextKey, String template, String testUser, Map<String, Object> context) {
        List<Variant> variants = Arrays.asList(
            new Variant("control", "control-value", false, 1.0f),
            new Variant("treatment", "treatment-value", false, 0.0f)
        );
        Map<String, String> testUsers = new HashMap<>();
        testUsers.put(testUser, "treatment");
        provider = createProviderWithResponse(template == null
                ? buildFlagsResponse(flagKey, contextKey, variants, Arrays.asList(new Rollout(1.0f)), testUsers)
                : buildTemplatedFlagsResponse(flagKey, contextKey, variants, testUsers, template));
        provider.startPollingForDefinitions();
        return provider.getVariantValue(flagKey, fallbackVariantValue, context);
    }

    @Test
    public void testTestUserOverrideUsesCombinedIdForEveryFlag() {
        // With a user and a company in the context the server looks test users up by the
        // distinct id it builds from them, whatever the flag's context.
        useHierarchicalGroupsConfig();
        String combined = "$company:company_123|$user:user_123";
        assertEquals("treatment-value", testUserVariant("department",
                "$company:{$company_id}|department:{department}", combined, specContext()));
        assertEquals("treatment-value", testUserVariant("device_id", "{device_id}", combined, specContext()));
        assertEquals("treatment-value", testUserVariant("department", null, combined, specContext()));
        // The raw distinct_id is no longer the key
        assertEquals("control-value", testUserVariant("department",
                "$company:{$company_id}|department:{department}", "user_123", specContext()));
    }

    @Test
    public void testTestUserOverrideUsesCombinedIdWithoutHierarchicalGroupsConfig() {
        // Ungated, like the template
        assertEquals("treatment-value", testUserVariant("department", null,
                "$company:company_123|$user:user_123", specContext()));
    }

    @Test
    public void testTestUserOverrideKeepsDistinctIdLookupWithoutUserAndCompany() {
        useHierarchicalGroupsConfig();
        Map<String, Object> noCompany = specContext();
        noCompany.remove("$company_id");
        assertEquals("treatment-value", testUserVariant("department", null, "user_123", noCompany));

        Map<String, Object> emptyUser = specContext();
        emptyUser.put("$user_id", "");
        assertEquals("treatment-value", testUserVariant("department", null, "user_123", emptyUser));
        assertEquals("control-value", testUserVariant("department", null, "$company:company_123|$user:", emptyUser));

        Map<String, Object> numericCompany = specContext();
        numericCompany.put("$company_id", 123);
        assertEquals("treatment-value", testUserVariant("department", null, "user_123", numericCompany));
        assertEquals("control-value", testUserVariant("department", null, "$company:123|$user:user_123",
                numericCompany));
    }

    @Test
    public void testNonHierarchicalContextMatchesMasterForTemplatedFlag() {
        // Without $company_id the template cannot resolve, so the flag assigns on the raw
        // distinct_id exactly as a flag without a template does.
        List<Variant> variants = Arrays.asList(
            new Variant("control", "control-value", false, 0.5f),
            new Variant("treatment", "treatment-value", false, 0.5f)
        );
        String templated = buildTemplatedFlagsResponse(flagKey, "distinct_id", variants, null,
                "$company:{$company_id}|$user:{$user_id}");
        String untemplated = buildFlagsResponse(flagKey, "distinct_id", variants, Arrays.asList(new Rollout(1.0f)), null);

        TestableHashingLocalFlagsProvider templatedProvider = new TestableHashingLocalFlagsProvider(config, SDK_VERSION, eventSender);
        templatedProvider.setMockResponse("/flags/definitions", templated);
        templatedProvider.startPollingForDefinitions();
        LocalFlagsProvider untemplatedProvider = createProviderWithResponse(untemplated);
        untemplatedProvider.startPollingForDefinitions();

        Set<Object> seen = new HashSet<>();
        for (int i = 0; i < 50; i++) {
            Map<String, Object> context = new HashMap<>();
            context.put("distinct_id", "user-" + i);
            context.put("$user_id", "user-" + i);
            Object expected = untemplatedProvider.getVariantValue(flagKey, fallbackVariantValue, context);
            assertEquals(expected, templatedProvider.getVariantValue(flagKey, fallbackVariantValue, context));
            seen.add(expected);
        }
        for (TestableHashingLocalFlagsProvider.HashCall call : templatedProvider.getHashCalls()) {
            assertTrue(call.contextValue.startsWith("user-"));
        }
        // Both variants were exercised, so the comparison covers the split.
        assertEquals(2, seen.size());
    }

    @Test
    public void testHierarchicalDistinctIdIsHashedAsSent() {
        useHierarchicalGroupsConfig();
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        String response = buildFlagsResponse(flagKey, distinctIdContextKey, variants, Arrays.asList(new Rollout(1.0f)), null);

        TestableHashingLocalFlagsProvider hashingProvider = new TestableHashingLocalFlagsProvider(config, SDK_VERSION, eventSender);
        hashingProvider.setMockResponse("/flags/definitions", response);
        hashingProvider.startPollingForDefinitions();

        Map<String, Object> context = hierarchicalContext("user-123", "acme");
        context.put("distinct_id", "$company:acme|$user:user-123");
        Object result = hashingProvider.getVariantValue(flagKey, fallbackVariantValue, context);

        assertEquals("value-a", result);
        assertEquals("$company:acme|$user:user-123", hashedContextValue(hashingProvider));
    }

    @Test
    public void testHierarchicalGroupFlagHashesOnRawGroupValue() {
        useHierarchicalGroupsConfig();
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        String response = buildFlagsResponse(flagKey, "department", variants, Arrays.asList(new Rollout(1.0f)), null);

        TestableHashingLocalFlagsProvider hashingProvider = new TestableHashingLocalFlagsProvider(config, SDK_VERSION, eventSender);
        hashingProvider.setMockResponse("/flags/definitions", response);
        hashingProvider.startPollingForDefinitions();

        Map<String, Object> context = hierarchicalContext("user-123", "acme");
        context.put("department", "finance");
        hashingProvider.getVariantValue(flagKey, fallbackVariantValue, context);

        assertEquals("finance", hashedContextValue(hashingProvider));
    }

    @Test
    public void testHierarchicalDeviceFlagHashesOnRawDeviceId() {
        useHierarchicalGroupsConfig();
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        String response = buildFlagsResponse(flagKey, "device_id", variants, Arrays.asList(new Rollout(1.0f)), null);

        TestableHashingLocalFlagsProvider hashingProvider = new TestableHashingLocalFlagsProvider(config, SDK_VERSION, eventSender);
        hashingProvider.setMockResponse("/flags/definitions", response);
        hashingProvider.startPollingForDefinitions();

        Map<String, Object> context = hierarchicalContext("user-123", "acme");
        context.put("device_id", "device-abc");
        hashingProvider.getVariantValue(flagKey, fallbackVariantValue, context);

        assertEquals("device-abc", hashedContextValue(hashingProvider));
    }

    @Test
    public void testHierarchicalExposureCarriesUserAndCompanyWithoutDistinctId() {
        // A flag assigned on $user_id evaluates locally without a distinct_id in the context.
        useHierarchicalGroupsConfig();
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        String response = buildFlagsResponse(flagKey, "$user_id", variants, Arrays.asList(new Rollout(1.0f)), null);

        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();
        Map<String, Object> context = hierarchicalContext("user-123", "acme");
        assertFalse(context.containsKey("distinct_id"));
        Object result = provider.getVariantValue(flagKey, fallbackVariantValue, context);

        assertEquals("value-a", result);
        assertEquals(1, eventSender.getEvents().size());
        MockEventSender.ExposureEvent event = eventSender.getEvents().get(0);
        assertNull(event.distinctId);
        assertEquals("user-123", event.properties.getString("$user_id"));
        assertEquals("acme", event.properties.getString("$company_id"));
    }

    @Test
    public void testHierarchicalExposureCarriesDistinctIdAlongsideUserAndCompany() {
        useHierarchicalGroupsConfig();
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        String response = buildFlagsResponse(flagKey, distinctIdContextKey, variants, Arrays.asList(new Rollout(1.0f)), null);

        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();
        Map<String, Object> context = hierarchicalContext("user-123", "acme");
        context.put("distinct_id", "$company:acme|$user:user-123");
        provider.getVariantValue(flagKey, fallbackVariantValue, context);

        assertEquals(1, eventSender.getEvents().size());
        MockEventSender.ExposureEvent event = eventSender.getEvents().get(0);
        assertEquals("$company:acme|$user:user-123", event.distinctId);
        assertEquals("user-123", event.properties.getString("$user_id"));
        assertEquals("acme", event.properties.getString("$company_id"));
    }

    @Test
    public void testHierarchicalTestUserOverrideMatchesDistinctIdAsSent() {
        useHierarchicalGroupsConfig();
        List<Variant> variants = Arrays.asList(
            new Variant("control", "control-value", false, 1.0f),
            new Variant("treatment", "treatment-value", false, 0.0f)
        );
        Map<String, String> testUsers = new HashMap<>();
        testUsers.put("$company:acme|$user:user-123", "treatment");
        String response = buildFlagsResponse(flagKey, distinctIdContextKey, variants, Arrays.asList(new Rollout(1.0f)), testUsers);

        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();
        Map<String, Object> context = hierarchicalContext("user-123", "acme");
        context.put("distinct_id", "$company:acme|$user:user-123");
        Object result = provider.getVariantValue(flagKey, fallbackVariantValue, context);

        assertEquals("treatment-value", result);
    }

    @Test
    public void testHierarchicalExposureWithBlankCombinedDistinctIdPartIsDropped() {
        useHierarchicalGroupsConfig();
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        String response = buildFlagsResponse(flagKey, distinctIdContextKey, variants, Arrays.asList(new Rollout(1.0f)), null);

        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();

        java.util.logging.Logger logger = java.util.logging.Logger.getLogger(LocalFlagsProvider.class.getName());
        List<java.util.logging.LogRecord> records = new ArrayList<>();
        java.util.logging.Handler handler = new java.util.logging.Handler() {
            public void publish(java.util.logging.LogRecord record) { records.add(record); }
            public void flush() {}
            public void close() {}
        };
        handler.setLevel(java.util.logging.Level.ALL);
        logger.addHandler(handler);
        try {
            for (String id : new String[] {"$company:|$user:u", "$company:c|$user:", "$company:|$user:", "$company: |$user:", "$company:c|$user:  "}) {
                records.clear();
                Map<String, Object> context = new HashMap<>();
                context.put("distinct_id", id);

                Object result = provider.getVariantValue(flagKey, fallbackVariantValue, context);

                assertEquals(id, "value-a", result);
                assertEquals(id, 0, eventSender.getEvents().size());
                assertTrue(id, records.stream().anyMatch(r -> r.getLevel() == java.util.logging.Level.WARNING
                    && r.getMessage().contains("distinct_id " + id + " names a")
                    && r.getMessage().contains("Nothing sent")));
            }

            // A valid combined id is still sent as given.
            Map<String, Object> context = new HashMap<>();
            context.put("distinct_id", "$company:acme|$user:user-123");
            provider.getVariantValue(flagKey, fallbackVariantValue, context);
            assertEquals(1, eventSender.getEvents().size());
            assertEquals("$company:acme|$user:user-123", eventSender.getEvents().get(0).distinctId);
        } finally {
            logger.removeHandler(handler);
        }
    }

    @Test
    public void testHierarchicalExposureWithConflictingCombinedDistinctIdIsDropped() {
        useHierarchicalGroupsConfig();
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        String response = buildFlagsResponse(flagKey, distinctIdContextKey, variants, Arrays.asList(new Rollout(1.0f)), null);

        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();

        java.util.logging.Logger logger = java.util.logging.Logger.getLogger(LocalFlagsProvider.class.getName());
        List<java.util.logging.LogRecord> records = new ArrayList<>();
        java.util.logging.Handler handler = new java.util.logging.Handler() {
            public void publish(java.util.logging.LogRecord record) { records.add(record); }
            public void flush() {}
            public void close() {}
        };
        handler.setLevel(java.util.logging.Level.ALL);
        logger.addHandler(handler);
        try {
            String id = "$company:acme|$user:user-123";
            String[][] cases = {
                // {$user_id, $company_id, expected conflict}
                {"user-123", "other", "names company acme, but $company_id is other"},
                {"user-456", "acme", "names user user-123, but $user_id is user-456"},
                {null, "other", "names company acme, but $company_id is other"},
            };
            for (String[] c : cases) {
                records.clear();
                Map<String, Object> context = new HashMap<>();
                context.put("distinct_id", id);
                if (c[0] != null) {
                    context.put("$user_id", c[0]);
                }
                if (c[1] != null) {
                    context.put("$company_id", c[1]);
                }

                Object result = provider.getVariantValue(flagKey, fallbackVariantValue, context);

                assertEquals(c[2], "value-a", result);
                assertEquals(c[2], 0, eventSender.getEvents().size());
                assertTrue(c[2], records.stream().anyMatch(r -> r.getLevel() == java.util.logging.Level.WARNING
                    && r.getMessage().contains("distinct_id " + id + " " + c[2])
                    && r.getMessage().contains("Nothing sent")));
            }

            // Matching ids, and ids that only partly accompany the combined id, are still sent.
            // A $user_id without a $company_id is never attached, so it cannot conflict.
            String[][] matching = {{"user-123", "acme"}, {"user-123", null}, {"user-456", null}, {null, "acme"}, {null, null}};
            for (String[] m : matching) {
                eventSender.reset();
                Map<String, Object> context = new HashMap<>();
                context.put("distinct_id", id);
                if (m[0] != null) {
                    context.put("$user_id", m[0]);
                }
                if (m[1] != null) {
                    context.put("$company_id", m[1]);
                }
                provider.getVariantValue(flagKey, fallbackVariantValue, context);
                assertEquals(1, eventSender.getEvents().size());
                assertEquals(id, eventSender.getEvents().get(0).distinctId);
                assertEquals(m[1] != null && m[0] != null, eventSender.getEvents().get(0).properties.has("$user_id"));
            }
        } finally {
            logger.removeHandler(handler);
        }
    }

    @Test
    public void testHierarchicalExposureTreatsWhitespaceIdsAsMissing() {
        useHierarchicalGroupsConfig();
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        String response = buildFlagsResponse(flagKey, "department", variants, Arrays.asList(new Rollout(1.0f)), null);

        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();

        java.util.logging.Logger logger = java.util.logging.Logger.getLogger(LocalFlagsProvider.class.getName());
        List<java.util.logging.LogRecord> records = new ArrayList<>();
        java.util.logging.Handler handler = new java.util.logging.Handler() {
            public void publish(java.util.logging.LogRecord record) { records.add(record); }
            public void flush() {}
            public void close() {}
        };
        handler.setLevel(java.util.logging.Level.ALL);
        logger.addHandler(handler);
        try {
            // Only a blank company: nothing attributes the exposure, so it is dropped and logged.
            for (String blank : new String[] {"", "   ", "\t"}) {
                records.clear();
                Map<String, Object> context = new HashMap<>();
                context.put("department", "finance");
                context.put("$company_id", blank);
                context.put("$user_id", "user-123");

                Object result = provider.getVariantValue(flagKey, fallbackVariantValue, context);

                assertEquals("value-a", result);
                assertEquals("[" + blank + "]", 0, eventSender.getEvents().size());
                assertTrue(records.stream().anyMatch(r -> r.getLevel() == java.util.logging.Level.WARNING
                    && r.getMessage().contains("Cannot track exposure event")));
            }

            // A blank $user_id is left off an exposure the company attributes.
            Map<String, Object> context = new HashMap<>();
            context.put("department", "finance");
            context.put("$company_id", "acme");
            context.put("$user_id", "  ");
            provider.getVariantValue(flagKey, fallbackVariantValue, context);
            assertEquals(1, eventSender.getEvents().size());
            MockEventSender.ExposureEvent event = eventSender.getEvents().get(0);
            assertEquals("acme", event.properties.getString("$company_id"));
            assertFalse(event.properties.has("$user_id"));

            // A blank $company_id is left off an exposure the distinct id attributes.
            eventSender.reset();
            context = new HashMap<>();
            context.put("department", "finance");
            context.put("distinct_id", "user-123");
            context.put("$company_id", "   ");
            provider.getVariantValue(flagKey, fallbackVariantValue, context);
            assertEquals(1, eventSender.getEvents().size());
            event = eventSender.getEvents().get(0);
            assertEquals("user-123", event.distinctId);
            assertFalse(event.properties.has("$company_id"));
        } finally {
            logger.removeHandler(handler);
        }
    }

    @Test
    public void testHierarchicalExposureAttachesOnlyStringIds() {
        useHierarchicalGroupsConfig();
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        String response = buildFlagsResponse(flagKey, "department", variants, Arrays.asList(new Rollout(1.0f)), null);

        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();

        java.util.logging.Logger logger = java.util.logging.Logger.getLogger(LocalFlagsProvider.class.getName());
        List<java.util.logging.LogRecord> records = new ArrayList<>();
        java.util.logging.Handler handler = new java.util.logging.Handler() {
            public void publish(java.util.logging.LogRecord record) { records.add(record); }
            public void flush() {}
            public void close() {}
        };
        handler.setLevel(java.util.logging.Level.ALL);
        logger.addHandler(handler);
        try {
            // A numeric $company_id is not an id, and a user is never attached without a company.
            Map<String, Object> context = new HashMap<>();
            context.put("department", "finance");
            context.put("distinct_id", "d1");
            context.put("$user_id", "u1");
            context.put("$company_id", 42);
            assertEquals("value-a", provider.getVariantValue(flagKey, fallbackVariantValue, context));
            assertEquals(1, eventSender.getEvents().size());
            MockEventSender.ExposureEvent event = eventSender.getEvents().get(0);
            assertEquals("d1", event.distinctId);
            assertFalse(event.properties.has("$user_id"));
            assertFalse(event.properties.has("$company_id"));

            // A numeric $user_id is left off; the string company is attached.
            eventSender.reset();
            context = new HashMap<>();
            context.put("department", "finance");
            context.put("distinct_id", "d1");
            context.put("$user_id", 7);
            context.put("$company_id", "acme");
            provider.getVariantValue(flagKey, fallbackVariantValue, context);
            assertEquals(1, eventSender.getEvents().size());
            event = eventSender.getEvents().get(0);
            assertEquals("d1", event.distinctId);
            assertEquals("acme", event.properties.getString("$company_id"));
            assertFalse(event.properties.has("$user_id"));

            // With no distinct_id, a numeric $company_id cannot attribute the exposure.
            eventSender.reset();
            records.clear();
            context = new HashMap<>();
            context.put("department", "finance");
            context.put("$user_id", "u1");
            context.put("$company_id", 42);
            assertEquals("value-a", provider.getVariantValue(flagKey, fallbackVariantValue, context));
            assertEquals(0, eventSender.getEvents().size());
            assertTrue(records.stream().anyMatch(r -> r.getLevel() == java.util.logging.Level.WARNING
                && r.getMessage().contains("Cannot track exposure event")));

            // String ids are attached as given.
            eventSender.reset();
            context = new HashMap<>();
            context.put("department", "finance");
            context.put("distinct_id", "d1");
            context.put("$user_id", "u1");
            context.put("$company_id", "acme");
            provider.getVariantValue(flagKey, fallbackVariantValue, context);
            assertEquals(1, eventSender.getEvents().size());
            event = eventSender.getEvents().get(0);
            assertEquals("d1", event.distinctId);
            assertEquals("u1", event.properties.getString("$user_id"));
            assertEquals("acme", event.properties.getString("$company_id"));
        } finally {
            logger.removeHandler(handler);
        }
    }

    @Test
    public void testExposureWithBlankCombinedDistinctIdPartIsSentWithoutHierarchicalGroups() {
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        String response = buildFlagsResponse(flagKey, distinctIdContextKey, variants, Arrays.asList(new Rollout(1.0f)), null);

        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();
        Map<String, Object> context = new HashMap<>();
        context.put("distinct_id", "$company: |$user:");
        provider.getVariantValue(flagKey, fallbackVariantValue, context);

        assertEquals(1, eventSender.getEvents().size());
        assertEquals("$company: |$user:", eventSender.getEvents().get(0).distinctId);
    }

    @Test
    public void testHierarchicalProjectEvaluatesOnDistinctIdAlone() {
        // The company no longer changes what is hashed, so a distinct id on its own evaluates
        // the same way it does on any other project.
        useHierarchicalGroupsConfig();
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        String response = buildFlagsResponse(flagKey, distinctIdContextKey, variants, Arrays.asList(new Rollout(1.0f)), null);

        provider = createProviderWithResponse(response);
        provider.startPollingForDefinitions();
        Map<String, Object> context = new HashMap<>();
        context.put("distinct_id", "user-123");
        Object result = provider.getVariantValue(flagKey, fallbackVariantValue, context);

        assertEquals("value-a", result);
    }

    @Test
    public void testLegacyProjectIgnoresCompanyIdInContext() {
        List<Variant> variants = Arrays.asList(new Variant("variant-a", "value-a", false, 1.0f));
        String response = buildFlagsResponse(flagKey, distinctIdContextKey, variants, Arrays.asList(new Rollout(1.0f)), null);

        TestableHashingLocalFlagsProvider hashingProvider = new TestableHashingLocalFlagsProvider(config, SDK_VERSION, eventSender);
        hashingProvider.setMockResponse("/flags/definitions", response);
        hashingProvider.startPollingForDefinitions();

        Map<String, Object> context = hierarchicalContext("user-123", "acme");
        context.put("distinct_id", "user-123");
        hashingProvider.getVariantValue(flagKey, fallbackVariantValue, context);

        assertEquals("user-123", hashedContextValue(hashingProvider));
        MockEventSender.ExposureEvent event = eventSender.getEvents().get(0);
        assertEquals("user-123", event.distinctId);
        assertFalse(event.properties.has("$company_id"));
        assertFalse(event.properties.has("$user_id"));
    }

    // #endregion
}
