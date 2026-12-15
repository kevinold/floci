package io.floci.aws.services.cognitoidentity;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.cognitoidentity.CognitoIdentityService.ResolvedIdentity;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.WebIdentityTrustPolicyEvaluator;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * {@code GetCredentialsForIdentity}, the enhanced flow of an identity pool: chooses the role of an identity and
 * assumes it on the identity's behalf.
 */
@ApplicationScoped
public class IdentityCredentialsService {

    private static final Logger LOG = Logger.getLogger(IdentityCredentialsService.class);
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final String UPPER_ALPHANUMERIC = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static final String ALPHANUMERIC = UPPER_ALPHANUMERIC + "abcdefghijklmnopqrstuvwxyz";
    private static final String PRINCIPAL = ServicePrincipals.of("cognito-identity");
    private static final String SESSION_NAME = "CognitoIdentityCredentials";
    /** "The AWS credentials from enhanced authentication are valid for one hour" (Developer Guide). */
    private static final Duration LIFETIME = Duration.ofHours(1);

    /**
     * The inline policy the Developer Guide ("IAM roles", "Access policies for unauthenticated identities") says
     * Cognito limits a guest's session to, with the actions it grants only in Regions enabled by default. The session
     * gets the managed policy as well.
     */
    private static final List<String> GUEST_ACTIONS = List.of("cloudwatch:*", "logs:*", "dynamodb:*", "kinesis:*",
            "mobileanalytics:*", "s3:*", "ses:*", "sns:*", "sqs:*", "lambda:*", "machinelearning:*", "execute-api:*",
            "iot:*", "gamelift:*", "cognito-identity:*", "cognito-idp:*", "lex:*", "polly:*", "comprehend:*",
            "translate:*", "transcribe:*", "rekognition:*", "mobiletargeting:*", "firehose:*", "appsync:*",
            "personalize:*", "sagemaker:InvokeEndpoint");
    private static final List<String> GUEST_ACTIONS_IN_DEFAULT_REGIONS = List.of("cognito-sync:*", "codewhisperer:*",
            "textract:DetectDocumentText", "textract:AnalyzeDocument", "sdb:*");
    private static final String GUEST_MANAGED_POLICY = "policy/AmazonCognitoUnAuthedIdentitiesSessionPolicy";

    private final CognitoIdentityService identities;
    private final IamService iamService;
    private final WebIdentityTrustPolicyEvaluator trustPolicies;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    @Inject
    public IdentityCredentialsService(CognitoIdentityService identities, IamService iamService,
                                      WebIdentityTrustPolicyEvaluator trustPolicies, RegionResolver regionResolver,
                                      ObjectMapper objectMapper, Clock clock) {
        this.identities = identities;
        this.iamService = iamService;
        this.trustPolicies = trustPolicies;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    public record IdentityCredentials(String identityId, String accessKeyId, String secretKey, String sessionToken,
                                      Instant expiration) {}

    public IdentityCredentials issue(String identityId, Map<String, String> logins, String customRoleArn,
                                     String region) {
        ResolvedIdentity identity = identities.resolveExistingIdentity(identityId, logins, region);
        String roleArn = identity.authenticated() ? authenticatedRole(identity, customRoleArn)
                : identity.pool().getRoles().get("unauthenticated");
        IamRole role = assumableRole(roleArn, identity);

        IdentityCredentials credentials = new IdentityCredentials(identity.identityId(),
                "ASIA" + random(UPPER_ALPHANUMERIC, 16), random(ALPHANUMERIC, 40), random(ALPHANUMERIC, 356),
                clock.instant().plus(LIFETIME));
        iamService.registerSession(credentials.accessKeyId(), credentials.secretKey(), credentials.sessionToken(),
                roleArn, credentials.expiration(),
                identity.authenticated() ? null : guestSessionPolicy(roleArn, region), regionResolver.getAccountId(),
                SESSION_NAME, role.getRoleId() == null ? null : role.getRoleId() + ":" + SESSION_NAME);
        iamService.recordWebIdentityProvider(credentials.accessKeyId(), PRINCIPAL);
        return credentials;
    }

    /**
     * The role of a signed-in identity, as the Developer Guide ("Using role-based access control") orders it: the
     * role {@code CustomRoleArn} names, when the token or its rules offer it; the token's preferred role, or the
     * first rule that matches; and otherwise what the mapping's {@code AmbiguousRoleResolution} says.
     */
    private String authenticatedRole(ResolvedIdentity identity, String customRoleArn) {
        String defaultRole = identity.pool().getRoles().get("authenticated");
        for (Map.Entry<String, String> login : identity.logins().entrySet()) {
            JsonNode claims = identities.loginClaims(login.getValue());
            JsonNode mapping = roleMapping(identity, login.getKey(), claims);
            if (mapping == null) {
                continue;
            }
            boolean byToken = "Token".equals(JsonNodes.asText(mapping.path("Type"), null));
            List<String> offered = byToken ? values(claims.path("cognito:roles"))
                    : matchingRules(mapping.path("RulesConfiguration").path("Rules"), claims);
            if (customRoleArn != null) {
                return offered.stream().filter(customRoleArn::equals).findFirst()
                        .orElseThrow(IdentityCredentialsService::noRole);
            }
            String chosen = byToken ? JsonNodes.asText(claims.path("cognito:preferred_role"), null)
                    : offered.stream().findFirst().orElse(null);
            if (chosen != null) {
                return chosen;
            }
            if ("Deny".equals(JsonNodes.asText(mapping.path("AmbiguousRoleResolution"), null))) {
                throw noRole();
            }
            return defaultRole;
        }
        if (customRoleArn != null) {
            throw noRole();
        }
        return defaultRole;
    }

    private JsonNode roleMapping(ResolvedIdentity identity, String provider, JsonNode claims) {
        JsonNode mappings = identity.pool().getRoleMappings();
        if (mappings == null) {
            return null;
        }
        return mappings.properties().stream()
                .filter(entry -> identities.mapsProvider(entry.getKey(), provider, claims))
                .map(Map.Entry::getValue)
                .findFirst().orElse(null);
    }

    private static List<String> matchingRules(JsonNode rules, JsonNode claims) {
        List<String> roles = new ArrayList<>();
        for (JsonNode rule : rules) {
            if (matches(rule, values(claims.path(JsonNodes.asText(rule.path("Claim"), ""))))) {
                roles.add(JsonNodes.asText(rule.path("RoleARN"), null));
            }
        }
        return roles;
    }

    // "If the match type is NotEqual and the claim doesn't exist, the rule is not evaluated."
    private static boolean matches(JsonNode rule, List<String> claim) {
        String value = JsonNodes.asText(rule.path("Value"), "");
        return switch (JsonNodes.asText(rule.path("MatchType"), "")) {
            case "Equals" -> claim.contains(value);
            case "NotEqual" -> !claim.isEmpty() && !claim.contains(value);
            case "StartsWith" -> claim.stream().anyMatch(held -> held.startsWith(value));
            case "Contains" -> claim.stream().anyMatch(held -> held.contains(value));
            default -> false;
        };
    }

    /** A claim's value, or each value of a list claim; none for a claim the token does not set. */
    private static List<String> values(JsonNode claim) {
        if (claim.isArray()) {
            return claim.valueStream().map(JsonNodes::asText).toList();
        }
        return claim.isValueNode() && !claim.isNull() ? List.of(JsonNodes.asText(claim)) : List.of();
    }

    private static AwsException noRole() {
        return new AwsException("NotAuthorizedException", "Token does not carry an allowed role for this identity.",
                400);
    }

    /**
     * The role, once its trust policy lets the identity assume it: the model answers a pool with no role for the
     * identity, and a role STS does not let it assume, with the same error.
     */
    private IamRole assumableRole(String roleArn, ResolvedIdentity identity) {
        Optional<IamRole> role = roleArn == null || !AwsArnUtils.isArn(roleArn) ? Optional.empty()
                : iamService.findRole(AwsArnUtils.accountOrDefault(roleArn, regionResolver.getAccountId()),
                        AwsArnUtils.parse(roleArn).resourceId());
        Map<String, List<String>> claims = Map.of(
                "aud", List.of(identity.pool().getIdentityPoolId()),
                "sub", List.of(identity.identityId()),
                "amr", identity.authenticationMethods());
        return role.filter(found -> IamService.roleArnMatches(roleArn, found))
                .filter(found -> trustPolicies.allows(found.getAssumeRolePolicyDocument(), PRINCIPAL, PRINCIPAL,
                        claims, SESSION_NAME, Map.of()))
                .orElseThrow(() -> {
                    LOG.debugv("Identity {0} may not assume role {1}", identity.identityId(), roleArn);
                    return new AwsException("InvalidIdentityPoolConfigurationException",
                            "Invalid identity pool configuration. Check assigned IAM roles for this pool.", 400);
                });
    }

    private String guestSessionPolicy(String roleArn, String region) {
        ObjectNode policy = objectMapper.createObjectNode();
        policy.put("Version", "2012-10-17");
        ArrayNode statements = policy.putArray("Statement");
        ObjectNode inline = statements.addObject();
        inline.put("Effect", "Allow");
        ArrayNode actions = inline.putArray("Action");
        GUEST_ACTIONS.forEach(actions::add);
        if (CognitoIdentityService.isDefaultRegion(region)) {
            GUEST_ACTIONS_IN_DEFAULT_REGIONS.forEach(actions::add);
        }
        inline.put("Resource", "*");
        String managedPolicyArn = AwsArnUtils.Arn.global(AwsArnUtils.parse(roleArn).partition(), "iam", "aws",
                GUEST_MANAGED_POLICY).toString();
        objectMapper.readTree(iamService.getPolicy(managedPolicyArn).getDefaultDocument()).path("Statement")
                .forEach(statements::add);
        return objectMapper.writeValueAsString(policy);
    }

    private static String random(String characters, int length) {
        StringBuilder value = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            value.append(characters.charAt(SECURE_RANDOM.nextInt(characters.length())));
        }
        return value.toString();
    }
}
