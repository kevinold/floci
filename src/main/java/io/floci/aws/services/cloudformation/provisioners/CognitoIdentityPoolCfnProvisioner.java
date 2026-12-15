package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cognitoidentity.CognitoIdentityService;
import io.floci.aws.services.cognitoidentity.model.CognitoIdentityProvider;
import io.floci.aws.services.cognitoidentity.model.IdentityPool;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::Cognito::IdentityPool} and {@code AWS::Cognito::IdentityPoolRoleAttachment}.
 *
 * <p>{@code Ref} and {@code Id} of a pool are its {@code <region>:<uuid>} id, and every property
 * updates in place: {@code UpdateIdentityPool} replaces the whole pool, so a property the template
 * drops goes back to its default. {@code PushSync}, {@code CognitoStreams} and {@code CognitoEvents}
 * configure Cognito Sync, which Floci does not have, and are ignored.
 *
 * <p>An attachment is the pool's roles and role mappings. A pool has one set of them, so the
 * attachment's id is the pool's, and another {@code IdentityPoolId} replaces it.
 */
@ApplicationScoped
public class CognitoIdentityPoolCfnProvisioner implements CfnResourceProvisioner {

    private static final String IDENTITY_POOL = "AWS::Cognito::IdentityPool";
    private static final String ROLE_ATTACHMENT = "AWS::Cognito::IdentityPoolRoleAttachment";
    private static final int MAX_NAME_LENGTH = 128;

    private final CognitoIdentityService identityService;

    @Inject
    public CognitoIdentityPoolCfnProvisioner(CognitoIdentityService identityService) {
        this.identityService = identityService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(IDENTITY_POOL, ROLE_ATTACHMENT);
    }

    @Override
    public boolean takesParentPhysicalId(String resourceType) {
        return ROLE_ATTACHMENT.equals(resourceType);
    }

    @Override
    public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
        if (IDENTITY_POOL.equals(resource.getResourceType())) {
            provisionPool(resource, properties, ctx);
        } else {
            provisionRoleAttachment(resource, properties, ctx);
        }
    }

    private void provisionPool(StackResource resource, JsonNode properties, ProvisionContext ctx) {
        Boolean allowUnauthenticated = ctx.resolveOptionalBoolean(properties, "AllowUnauthenticatedIdentities");
        if (allowUnauthenticated == null) {
            throw missing(IDENTITY_POOL, "AllowUnauthenticatedIdentities");
        }
        IdentityPool spec = new IdentityPool();
        spec.setAllowUnauthenticatedIdentities(allowUnauthenticated);
        spec.setAllowClassicFlow(Boolean.TRUE.equals(ctx.resolveOptionalBoolean(properties, "AllowClassicFlow")));
        spec.setDeveloperProviderName(ctx.resolveOptionalWritten(properties, "DeveloperProviderName"));
        spec.setSupportedLoginProviders(strings(resolved(properties, "SupportedLoginProviders", ctx)));
        spec.setOpenIdConnectProviderArns(ctx.resolveStringList(properties, "OpenIdConnectProviderARNs"));
        spec.setSamlProviderArns(ctx.resolveStringList(properties, "SamlProviderARNs"));
        spec.setIdentityPoolTags(ctx.resolveTags(properties, "IdentityPoolTags"));
        spec.setCognitoIdentityProviders(userPools(resolved(properties, "CognitoIdentityProviders", ctx)));

        IdentityPool prior = ctx.isUpdate()
                && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), resource.getAttributes())
                ? identityService.describeIdentityPool(ctx.priorPhysicalId(), ctx.region()) : null;
        spec.setIdentityPoolName(poolName(resource, properties, prior, ctx));

        IdentityPool pool;
        if (prior == null) {
            pool = identityService.createIdentityPool(spec, ctx.region());
        } else {
            spec.setIdentityPoolId(prior.getIdentityPoolId());
            pool = identityService.updateIdentityPool(spec, ctx.region());
        }
        resource.setPhysicalId(pool.getIdentityPoolId());
        resource.getAttributes().put("Id", pool.getIdentityPoolId());
        resource.getAttributes().put("Name", pool.getIdentityPoolName());
    }

    /** The template's name, or a generated one, which a later update that names none keeps. */
    private static String poolName(StackResource resource, JsonNode properties, IdentityPool prior,
                                   ProvisionContext ctx) {
        String name = ctx.resolveOptionalWritten(properties, "IdentityPoolName");
        if (name != null) {
            return name;
        }
        return prior != null && ctx.isGeneratedPhysicalName(prior.getIdentityPoolName(), resource.getLogicalId(),
                MAX_NAME_LENGTH, false)
                ? prior.getIdentityPoolName()
                : ctx.generatePhysicalName(resource.getLogicalId(), MAX_NAME_LENGTH, false);
    }

    private static List<CognitoIdentityProvider> userPools(JsonNode entries) {
        List<CognitoIdentityProvider> providers = new ArrayList<>();
        for (JsonNode entry : entries) {
            CognitoIdentityProvider provider = new CognitoIdentityProvider();
            provider.setProviderName(JsonNodes.asText(entry.path("ProviderName"), null));
            provider.setClientId(JsonNodes.asText(entry.path("ClientId"), null));
            provider.setServerSideTokenCheck(
                    Boolean.parseBoolean(JsonNodes.asText(entry.path("ServerSideTokenCheck"), "false")));
            providers.add(provider);
        }
        return providers;
    }

    private void provisionRoleAttachment(StackResource resource, JsonNode properties, ProvisionContext ctx) {
        String identityPoolId = ctx.resolveOptional(properties, "IdentityPoolId");
        if (identityPoolId == null || identityPoolId.isBlank()) {
            throw missing(ROLE_ATTACHMENT, "IdentityPoolId");
        }
        Map<String, String> attributesBefore = new HashMap<>(resource.getAttributes());
        identityService.setIdentityPoolRoles(identityPoolId, strings(resolved(properties, "Roles", ctx)),
                roleMappings(resolved(properties, "RoleMappings", ctx)), ctx.region());
        resource.setPhysicalId(identityPoolId);
        resource.getAttributes().put("Id", identityPoolId);
        ReplacementCleanup.record(resource, ctx, attributesBefore);
    }

    /**
     * The service keys a mapping by its identity provider. A template may put the provider in
     * {@code IdentityProvider} instead, because a mapping's key cannot be an intrinsic function.
     */
    private static ObjectNode roleMappings(JsonNode declared) {
        ObjectNode mappings = JsonNodeFactory.instance.objectNode();
        declared.properties().forEach(entry -> {
            ObjectNode mapping = entry.getValue().isObject()
                    ? ((ObjectNode) entry.getValue()).deepCopy() : JsonNodeFactory.instance.objectNode();
            mappings.set(JsonNodes.asText(mapping.path("IdentityProvider"), entry.getKey()), mapping);
            mapping.remove("IdentityProvider");
        });
        return mappings;
    }

    /** The property with its intrinsics resolved, or a missing node when the template does not declare it. */
    private static JsonNode resolved(JsonNode properties, String name, ProvisionContext ctx) {
        if (properties == null || !properties.hasNonNull(name)) {
            return JsonNodeFactory.instance.missingNode();
        }
        return ctx.engine().resolveNodeOmittingNoValue(properties.get(name));
    }

    private static Map<String, String> strings(JsonNode node) {
        Map<String, String> values = new LinkedHashMap<>();
        node.properties().forEach(entry -> values.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        return values;
    }

    private static AwsException missing(String type, String property) {
        return new AwsException("ValidationError", type + " requires " + property, 400);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (IDENTITY_POOL.equals(resourceType)) {
            CfnDeletes.safeDelete("Cognito identity pool", physicalId,
                    () -> identityService.deleteIdentityPool(physicalId, region), "ResourceNotFoundException");
        } else {
            CfnDeletes.safeDelete("Cognito identity pool role attachment", physicalId,
                    () -> identityService.setIdentityPoolRoles(physicalId, Map.of(), null, region),
                    "ResourceNotFoundException");
        }
    }
}
