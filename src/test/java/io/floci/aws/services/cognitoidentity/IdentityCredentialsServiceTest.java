package io.floci.aws.services.cognitoidentity;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cognito.CognitoService;
import io.floci.aws.services.cognitoidentity.IdentityCredentialsService.IdentityCredentials;
import io.floci.aws.services.cognitoidentity.model.CognitoIdentityProvider;
import io.floci.aws.services.cognitoidentity.model.IdentityPool;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.WebIdentityTrustPolicyEvaluator;
import io.floci.aws.services.iam.model.IamPolicy;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class IdentityCredentialsServiceTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final Instant NOW = Instant.parse("2026-06-17T12:00:00Z");
    private static final String FLOCI = "http://floci.test:4566";
    private static final String NORTH = "cognito-idp.us-east-1.amazonaws.com/us-east-1_north";
    private static final String SOUTH = "cognito-idp.us-east-1.amazonaws.com/us-east-1_south";
    private static final String OIDC = "login.example.com";
    private static final String DEVELOPER = "login.developer.example.com";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final CognitoService userPools = mock(CognitoService.class);
    private final IamService iam = mock(IamService.class);
    private final RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
    private final CognitoIdentityService identities = new CognitoIdentityService(
            new InMemoryStorageFactory(ACCOUNT).withStore("cognitoidentity-pools.json",
                    new AccountAwareStorageBackend<>(new InMemoryStorage<String, IdentityPool>(), null, ACCOUNT)),
            regions, MAPPER, userPools);
    private final IdentityCredentialsService credentials = new IdentityCredentialsService(identities, iam,
            new WebIdentityTrustPolicyEvaluator(MAPPER, new IamPolicyEvaluator(MAPPER)), regions, MAPPER,
            Clock.fixed(NOW, ZoneOffset.UTC));

    private String poolId;

    @BeforeEach
    void poolWithBothRoles() {
        when(userPools.getIssuer(anyString())).thenAnswer(call -> FLOCI + "/" + call.getArgument(0));
        when(userPools.verifiedIssuingPoolId(anyString())).thenAnswer(call -> {
            String issuer = identities.loginClaims(call.getArgument(0)).path("iss").asString();
            return Optional.of(issuer.substring(issuer.lastIndexOf('/') + 1));
        });
        IamPolicy managed = mock(IamPolicy.class);
        when(managed.getDefaultDocument()).thenReturn("""
                {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": ["rum:PutRumEvents"],
                  "Resource": "*"}]}""");
        when(iam.getPolicy("arn:aws:iam::aws:policy/AmazonCognitoUnAuthedIdentitiesSessionPolicy"))
                .thenReturn(managed);

        IdentityPool spec = new IdentityPool();
        spec.setIdentityPoolName("credentials");
        spec.setAllowUnauthenticatedIdentities(true);
        spec.setDeveloperProviderName(DEVELOPER);
        spec.setCognitoIdentityProviders(new ArrayList<>(List.of(provider(NORTH), provider(SOUTH))));
        spec.setOpenIdConnectProviderArns(new ArrayList<>(List.of(
                "arn:aws:iam::000000000000:oidc-provider/" + OIDC)));
        poolId = identities.createIdentityPool(spec, REGION).getIdentityPoolId();
        for (String role : List.of("member", "staff", "admin")) {
            role(role, "authenticated", poolId);
        }
        role("guest", "unauthenticated", poolId);
        roles("""
                null""");
    }

    @Test
    void aSignedInIdentityGetsAnHourOfTheAuthenticatedRole() {
        Map<String, String> login = Map.of(NORTH, idToken("us-east-1_north", "ivy", ""));
        String identity = identities.getId(poolId, login, REGION);

        IdentityCredentials issued = credentials.issue(identity, login, null, REGION);

        assertEquals(identity, issued.identityId());
        assertEquals(NOW.plus(Duration.ofHours(1)), issued.expiration());
        assertTrue(issued.accessKeyId().matches("ASIA[A-Z0-9]{16}"), issued.accessKeyId());
        verify(iam).registerSession(issued.accessKeyId(), issued.secretKey(), issued.sessionToken(), arn("member"),
                issued.expiration(), null, ACCOUNT, "CognitoIdentityCredentials",
                "AROAMEMBER:CognitoIdentityCredentials");
    }

    @Test
    void aGuestGetsTheUnauthenticatedRoleUnderTheScopeDownPolicy() {
        String guest = identities.getId(poolId, null, REGION);

        credentials.issue(guest, null, null, REGION);

        ArgumentCaptor<String> policy = ArgumentCaptor.forClass(String.class);
        verify(iam).registerSession(anyString(), anyString(), anyString(), eq(arn("guest")), any(), policy.capture(),
                eq(ACCOUNT), anyString(), anyString());
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(MAPPER);
        assertEquals(List.of("ALLOW", "ALLOW", "ALLOW", "DENY"),
                List.of("s3:GetObject", "textract:AnalyzeDocument", "rum:PutRumEvents", "iam:ListRoles").stream()
                        .map(action -> evaluator.evaluate(List.of(policy.getValue()), action, "*").name()).toList());
    }

    @Test
    void anIdentityWithLoginsIsRefusedWithoutThemAndAnUnknownOneIsNotFound() {
        String identity = identities.getId(poolId, Map.of(NORTH, idToken("us-east-1_north", "ivy", "")), REGION);

        assertRefused("NotAuthorizedException", () -> credentials.issue(identity, null, null, REGION));
        assertRefused("ResourceNotFoundException", () -> credentials.issue(
                "us-east-1:00000000-0000-0000-0000-000000000000", null, null, REGION));
        assertRefused("ValidationException", () -> credentials.issue("nonsense", null, null, REGION));
        assertRefused("ResourceConflictException", () -> credentials.issue(identity,
                Map.of(NORTH, idToken("us-east-1_north", "jon", "")), null, REGION));
    }

    @Test
    void aGuestWhoSignsInKeepsTheIdentityUnlessTheLoginHasOne() {
        String guest = identities.getId(poolId, null, REGION);
        Map<String, String> ivy = Map.of(NORTH, idToken("us-east-1_north", "ivy", ""));
        assertEquals(guest, credentials.issue(guest, ivy, null, REGION).identityId());
        assertEquals(guest, identities.getId(poolId, ivy, REGION));
        assertRefused("NotAuthorizedException", () -> credentials.issue(guest, null, null, REGION));

        String secondGuest = identities.getId(poolId, null, REGION);
        assertNotEquals(guest, secondGuest);
        assertEquals(guest, credentials.issue(secondGuest, ivy, null, REGION).identityId());
    }

    @Test
    void twoIdentitiesMergeIntoTheOneTheLoginHolds() {
        Map<String, String> north = Map.of(NORTH, idToken("us-east-1_north", "ivy", ""));
        Map<String, String> south = Map.of(SOUTH, idToken("us-east-1_south", "kim", ""));
        String first = identities.getId(poolId, north, REGION);
        String second = identities.getId(poolId, south, REGION);

        assertEquals(second, credentials.issue(first, south, null, REGION).identityId());
        assertEquals(second, identities.getId(poolId, north, REGION));
    }

    /**
     * A client keeps sending the guest id it stored until an answer replaces it, so calls it starts before the merge
     * is answered still carry the merged guest's id. The guide: once merged, "the other is disabled" and "the
     * identity ID of the parent/owner is returned". Inferred until recorded on AWS: the merged id with the parent's
     * login keeps answering for the parent, and without a login it is refused, as a disabled identity.
     */
    @Test
    void aMergedGuestIdWithTheLoginKeepsAnsweringForTheParentAndIsRefusedWithoutIt() {
        Map<String, String> ivy = Map.of(NORTH, idToken("us-east-1_north", "ivy", ""));
        String owner = identities.getId(poolId, ivy, REGION);
        String merged = identities.getId(poolId, null, REGION);
        Map<String, String> lea = Map.of(NORTH, idToken("us-east-1_north", "lea", ""));
        String linked = identities.getId(poolId, null, REGION);

        for (int call = 1; call <= 5; call++) {
            assertEquals(owner, credentials.issue(merged, ivy, null, REGION).identityId(), "merged, call " + call);
            assertEquals(linked, credentials.issue(linked, lea, null, REGION).identityId(), "linked, call " + call);
        }

        verify(iam, times(10)).registerSession(anyString(), anyString(), anyString(), eq(arn("member")), any(),
                isNull(), eq(ACCOUNT), anyString(), anyString());
        assertRefused("NotAuthorizedException", () -> credentials.issue(merged, null, null, REGION));
        assertEquals(owner, identities.getId(poolId, ivy, REGION));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            // claims of the token                                           | resolution        | asked | role
            "`,\"cognito:roles\":[\"staff\",\"admin\"],\"cognito:preferred_role\":\"staff\"` | Deny | | staff",
            "`,\"cognito:roles\":[\"staff\",\"admin\"],\"cognito:preferred_role\":\"staff\"` | Deny | admin | admin",
            "`,\"cognito:roles\":[\"staff\",\"admin\"],\"cognito:preferred_role\":\"staff\"` | Deny | member |",
            "`,\"cognito:roles\":[\"staff\",\"admin\"]`                      | AuthenticatedRole | | member",
            "`,\"cognito:roles\":[\"staff\",\"admin\"]`                      | Deny              | |",
            "``                                                              | AuthenticatedRole | | member"})
    void aTokenMappingTakesTheRolesTheTokenNames(String claims, String resolution, String asked, String expected) {
        roles("""
                {"%s:app-client": {"Type": "Token", "AmbiguousRoleResolution": "%s"}}""".formatted(NORTH, resolution));

        assertRole(expected, Map.of(NORTH, idToken("us-east-1_north", "ivy", withArns(claims))), asked);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "`,\"team\":\"blue-ops\"` | Deny              | | staff",
            "`,\"team\":\"blue\"`     | Deny              | | admin",
            "`,\"team\":\"red\"`      | Deny              | | admin",
            "`,\"team\":\"blue-ops\"` | Deny              | admin | admin",
            "`,\"team\":\"blue-ops\"` | Deny              | member |",
            "``                       | AuthenticatedRole | | member",
            "``                       | Deny              | |"})
    void aRulesMappingTakesTheFirstRuleThatMatches(String claims, String resolution, String asked, String expected) {
        roles("""
                {"arn:aws:iam::000000000000:oidc-provider/%s": {"Type": "Rules", "AmbiguousRoleResolution": "%s",
                  "RulesConfiguration": {"Rules": [
                    {"Claim": "team", "MatchType": "Contains", "Value": "-ops", "RoleARN": "%s"},
                    {"Claim": "team", "MatchType": "StartsWith", "Value": "blue", "RoleARN": "%s"},
                    {"Claim": "team", "MatchType": "NotEqual", "Value": "green", "RoleARN": "%s"}]}}}
                """.formatted(OIDC, resolution, arn("staff"), arn("admin"), arn("admin")));

        assertRole(expected, Map.of(OIDC, token("https://" + OIDC, "ivy", claims)), asked);
    }

    @Test
    void aPoolWithoutARoleOrARoleThatDoesNotTrustItIsMisconfigured() {
        Map<String, String> login = Map.of(NORTH, idToken("us-east-1_north", "ivy", ""));
        String identity = identities.getId(poolId, login, REGION);

        role("member", "authenticated", "us-east-1:another-pool");
        assertRefused("InvalidIdentityPoolConfigurationException",
                () -> credentials.issue(identity, login, null, REGION));
        role("member", "unauthenticated", poolId);
        assertRefused("InvalidIdentityPoolConfigurationException",
                () -> credentials.issue(identity, login, null, REGION));
        identities.setIdentityPoolRoles(poolId, Map.of("unauthenticated", arn("guest")), null, REGION);
        assertRefused("InvalidIdentityPoolConfigurationException",
                () -> credentials.issue(identity, login, null, REGION));
    }

    @Test
    void aDeveloperIdentityPresentsItsTokenUnderTheTokensIssuer() {
        String issuer = "cognito-identity.amazonaws.com";
        CognitoIdentityService.DeveloperOpenIdToken ivy = identities.getOpenIdTokenForDeveloperIdentity(poolId, null,
                Map.of(DEVELOPER, "ivy"), null, null, REGION);
        CognitoIdentityService.DeveloperOpenIdToken jon = identities.getOpenIdTokenForDeveloperIdentity(poolId, null,
                Map.of(DEVELOPER, "jon"), null, null, REGION);

        assertEquals(ivy.identityId(), credentials.issue(ivy.identityId(), Map.of(issuer, ivy.token()), null, REGION)
                .identityId());
        verify(iam).registerSession(anyString(), anyString(), anyString(), eq(arn("member")), any(), eq(null),
                eq(ACCOUNT), anyString(), anyString());
        assertRefused("NotAuthorizedException", () -> credentials.issue(ivy.identityId(),
                Map.of(issuer, jon.token()), null, REGION));
        String forged = ivy.token().substring(0, ivy.token().lastIndexOf('.') + 1) + "Zm9yZ2Vk";
        assertRefused("NotAuthorizedException", () -> credentials.issue(ivy.identityId(), Map.of(issuer, forged),
                null, REGION));
    }

    private void assertRole(String expected, Map<String, String> login, String asked) {
        String identity = identities.getId(poolId, login, REGION);
        String custom = asked == null ? null : arn(asked);
        if (expected == null) {
            assertRefused("NotAuthorizedException", () -> credentials.issue(identity, login, custom, REGION));
            return;
        }
        credentials.issue(identity, login, custom, REGION);
        ArgumentCaptor<String> policy = ArgumentCaptor.forClass(String.class);
        verify(iam).registerSession(anyString(), anyString(), anyString(), eq(arn(expected)), any(), policy.capture(),
                eq(ACCOUNT), anyString(), anyString());
        assertNull(policy.getValue());
    }

    private void roles(String mappings) {
        identities.setIdentityPoolRoles(poolId, Map.of("authenticated", arn("member"), "unauthenticated",
                arn("guest")), MAPPER.readTree(mappings), REGION);
    }

    private void role(String name, String amr, String audience) {
        IamRole role = new IamRole();
        role.setRoleName(name);
        role.setArn(arn(name));
        role.setRoleId("AROA" + name.toUpperCase());
        role.setAssumeRolePolicyDocument("""
                {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
                  "Principal": {"Federated": "cognito-identity.amazonaws.com"},
                  "Action": "sts:AssumeRoleWithWebIdentity",
                  "Condition": {"StringEquals": {"cognito-identity.amazonaws.com:aud": "%s"},
                    "ForAnyValue:StringLike": {"cognito-identity.amazonaws.com:amr": "%s"}}}]}
                """.formatted(audience, amr));
        when(iam.findRole(ACCOUNT, name)).thenReturn(Optional.of(role));
    }

    private static String arn(String role) {
        return "arn:aws:iam::000000000000:role/" + role;
    }

    private static String withArns(String claims) {
        return claims.replaceAll("\"(staff|admin)\"", "\"arn:aws:iam::000000000000:role/$1\"");
    }

    private static CognitoIdentityProvider provider(String name) {
        CognitoIdentityProvider provider = new CognitoIdentityProvider();
        provider.setProviderName(name);
        provider.setClientId("app-client");
        return provider;
    }

    private static String idToken(String userPoolId, String subject, String claims) {
        return token(FLOCI + "/" + userPoolId, subject, claims);
    }

    private static String token(String issuer, String subject, String claims) {
        return Base64Url.encode("{\"alg\":\"RS256\",\"typ\":\"JWT\"}") + "." + Base64Url.encode("{\"iss\":\"" + issuer
                + "\",\"sub\":\"" + subject + "\",\"aud\":\"app-client\"" + claims + "}") + ".c2lnbmF0dXJl";
    }

    private static void assertRefused(String code, Executable call) {
        AwsException refused = assertThrows(AwsException.class, call);
        assertEquals(code, refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
    }
}
