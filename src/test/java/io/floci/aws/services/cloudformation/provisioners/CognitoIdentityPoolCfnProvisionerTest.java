package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cognitoidentity.CognitoIdentityService;
import io.floci.aws.services.cognitoidentity.model.CognitoIdentityProvider;
import io.floci.aws.services.cognitoidentity.model.IdentityPool;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CognitoIdentityPoolCfnProvisionerTest {

    private static final String POOL = "AWS::Cognito::IdentityPool";
    private static final String ATTACHMENT = "AWS::Cognito::IdentityPoolRoleAttachment";
    private static final String REGION = "us-east-1";
    private static final String POOL_ID = "us-east-1:11111111-2222-3333-4444-555555555555";
    private static final String OTHER_POOL_ID = "us-east-1:66666666-7777-8888-9999-000000000000";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final CognitoIdentityService identity = mock(CognitoIdentityService.class);
    private final CognitoIdentityPoolCfnProvisioner provisioner = new CognitoIdentityPoolCfnProvisioner(identity);

    @Test
    void createsThePoolFromEveryPropertyAndReturnsItsIdAndName() {
        when(identity.createIdentityPool(any(), eq(REGION))).thenAnswer(call -> {
            IdentityPool created = call.getArgument(0);
            created.setIdentityPoolId(POOL_ID);
            return created;
        });
        StackResource resource = resource(POOL);

        provisioner.provision(resource, json("""
                {"IdentityPoolName": "orders", "AllowUnauthenticatedIdentities": "true", "AllowClassicFlow": true,
                 "DeveloperProviderName": "login.example",
                 "SupportedLoginProviders": {"graph.example.com": "app-1"},
                 "OpenIdConnectProviderARNs": ["oidc-arn"], "SamlProviderARNs": ["saml-arn"],
                 "IdentityPoolTags": [{"Key": "team", "Value": "orders"}],
                 "CognitoIdentityProviders": [
                   {"ProviderName": "pool-1", "ClientId": "client-1", "ServerSideTokenCheck": "true"},
                   {"ProviderName": "pool-2", "ClientId": "client-2"}]}
                """), context(null));

        ArgumentCaptor<IdentityPool> spec = ArgumentCaptor.forClass(IdentityPool.class);
        verify(identity).createIdentityPool(spec.capture(), eq(REGION));
        IdentityPool pool = spec.getValue();
        assertEquals("orders", pool.getIdentityPoolName());
        assertTrue(pool.isAllowUnauthenticatedIdentities());
        assertTrue(pool.isAllowClassicFlow());
        assertEquals("login.example", pool.getDeveloperProviderName());
        assertEquals(Map.of("graph.example.com", "app-1"), pool.getSupportedLoginProviders());
        assertEquals(List.of("oidc-arn"), pool.getOpenIdConnectProviderArns());
        assertEquals(List.of("saml-arn"), pool.getSamlProviderArns());
        assertEquals(Map.of("team", "orders"), pool.getIdentityPoolTags());
        assertEquals(List.of("pool-1", "pool-2"), pool.getCognitoIdentityProviders().stream()
                .map(CognitoIdentityProvider::getProviderName).toList());
        assertEquals("client-1", pool.getCognitoIdentityProviders().getFirst().getClientId());
        assertTrue(pool.getCognitoIdentityProviders().getFirst().isServerSideTokenCheck());
        assertFalse(pool.getCognitoIdentityProviders().getLast().isServerSideTokenCheck());
        assertEquals(POOL_ID, resource.getPhysicalId());
        assertEquals(POOL_ID, resource.getAttributes().get("Id"));
        assertEquals("orders", resource.getAttributes().get("Name"));
    }

    @Test
    void anUpdateReplacesTheWholePoolAndKeepsItsGeneratedName() {
        String generated = context(null).generatePhysicalName("Pool", 128, false);
        IdentityPool stored = pool(generated);
        when(identity.describeIdentityPool(POOL_ID, REGION)).thenReturn(stored);
        when(identity.updateIdentityPool(any(), eq(REGION))).thenAnswer(call -> call.getArgument(0));
        StackResource resource = resource(POOL);
        resource.setPhysicalId(POOL_ID);

        provisioner.provision(resource, json("{\"AllowUnauthenticatedIdentities\": false}"), context(POOL_ID));

        ArgumentCaptor<IdentityPool> spec = ArgumentCaptor.forClass(IdentityPool.class);
        verify(identity).updateIdentityPool(spec.capture(), eq(REGION));
        assertEquals(POOL_ID, spec.getValue().getIdentityPoolId());
        assertEquals(generated, spec.getValue().getIdentityPoolName());
        assertEquals(Map.of(), spec.getValue().getIdentityPoolTags());
        assertEquals(List.of(), spec.getValue().getCognitoIdentityProviders());
        verify(identity, never()).createIdentityPool(any(), any());
        assertEquals(POOL_ID, resource.getPhysicalId());
    }

    @Test
    void droppingTheNameGeneratesOne() {
        when(identity.describeIdentityPool(POOL_ID, REGION)).thenReturn(pool("orders"));
        when(identity.updateIdentityPool(any(), eq(REGION))).thenAnswer(call -> call.getArgument(0));
        StackResource resource = resource(POOL);
        resource.setPhysicalId(POOL_ID);

        provisioner.provision(resource, json("{\"AllowUnauthenticatedIdentities\": false}"), context(POOL_ID));

        assertTrue(resource.getAttributes().get("Name").matches("stack-Pool-[0-9a-f]{12}"),
                resource.getAttributes().get("Name"));
    }

    @Test
    void aPoolNeedsAllowUnauthenticatedIdentities() {
        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(POOL), json("{}"), context(null)));
        assertEquals("ValidationError", refused.getErrorCode());
        verifyNoInteractions(identity);
    }

    @Test
    void anAttachmentSetsTheRolesAndKeysEachMappingByItsProvider() {
        StackResource resource = resource(ATTACHMENT);

        provisioner.provision(resource, json("""
                {"IdentityPoolId": "%s", "Roles": {"authenticated": "role-arn"},
                 "RoleMappings": {
                   "web": {"IdentityProvider": "pool-1:client-1", "Type": "Token",
                           "AmbiguousRoleResolution": "AuthenticatedRole"},
                   "graph.example.com": {"Type": "Token"}}}
                """.formatted(POOL_ID)), context(null));

        ArgumentCaptor<JsonNode> mappings = ArgumentCaptor.forClass(JsonNode.class);
        verify(identity).setIdentityPoolRoles(eq(POOL_ID), eq(Map.of("authenticated", "role-arn")),
                mappings.capture(), eq(REGION));
        assertEquals(json("""
                {"pool-1:client-1": {"Type": "Token", "AmbiguousRoleResolution": "AuthenticatedRole"},
                 "graph.example.com": {"Type": "Token"}}
                """), mappings.getValue());
        assertEquals(POOL_ID, resource.getPhysicalId());
        assertEquals(POOL_ID, resource.getAttributes().get("Id"));
        assertTrue(provisioner.takesParentPhysicalId(ATTACHMENT));
        assertFalse(provisioner.takesParentPhysicalId(POOL));
    }

    @Test
    void anotherPoolReplacesTheAttachmentAndClearsTheOldPoolsRolesOnceCommitted() {
        StackResource resource = resource(ATTACHMENT);
        provisioner.provision(resource, attachment(POOL_ID), context(null));

        provisioner.provision(resource, attachment(OTHER_POOL_ID), context(POOL_ID));

        assertEquals(OTHER_POOL_ID, resource.getPhysicalId());
        assertTrue(provisioner.hasReplacementUpdate(resource));
        verify(identity, never()).setIdentityPoolRoles(eq(POOL_ID), eq(Map.of()), any(), any());
        assertTrue(provisioner.completeUpdate(resource).complete());
        verify(identity).setIdentityPoolRoles(POOL_ID, Map.of(), null, REGION);
    }

    @Test
    void deleteRemovesThePoolAndClearsTheRolesAndToleratesAPoolThatIsGone() {
        provisioner.delete(POOL, POOL_ID, REGION);
        verify(identity).deleteIdentityPool(POOL_ID, REGION);
        provisioner.delete(ATTACHMENT, POOL_ID, REGION);
        verify(identity).setIdentityPoolRoles(POOL_ID, Map.of(), null, REGION);

        AwsException gone = new AwsException("ResourceNotFoundException", "gone", 404);
        doThrow(gone).when(identity).deleteIdentityPool(POOL_ID, REGION);
        when(identity.setIdentityPoolRoles(POOL_ID, Map.of(), null, REGION)).thenThrow(gone);
        assertDoesNotThrow(() -> provisioner.delete(POOL, POOL_ID, REGION));
        assertDoesNotThrow(() -> provisioner.delete(ATTACHMENT, POOL_ID, REGION));
    }

    @Test
    void aStubAnOlderFlociLeftBecomesARealPool() {
        when(identity.createIdentityPool(any(), eq(REGION))).thenAnswer(call -> {
            IdentityPool created = call.getArgument(0);
            created.setIdentityPoolId(POOL_ID);
            return created;
        });
        StackResource resource = resource(POOL);
        resource.setPhysicalId("Pool-0a1b2c3d");
        resource.getAttributes().put("Arn", "arn:aws:stub:::Pool");
        assertTrue(CfnResourceDispatcher.isStub(resource.getPhysicalId(), resource.getAttributes()));

        provisioner.provision(resource, json("{\"AllowUnauthenticatedIdentities\": true}"),
                context("Pool-0a1b2c3d"));

        verify(identity, never()).describeIdentityPool(any(), any());
        assertEquals(POOL_ID, resource.getPhysicalId());
    }

    private JsonNode attachment(String poolId) {
        return json("{\"IdentityPoolId\": \"" + poolId + "\", \"Roles\": {\"authenticated\": \"role-arn\"}}");
    }

    private JsonNode json(String text) {
        return mapper.readTree(text);
    }

    private static IdentityPool pool(String name) {
        IdentityPool pool = new IdentityPool();
        pool.setIdentityPoolId(POOL_ID);
        pool.setIdentityPoolName(name);
        return pool;
    }

    private static StackResource resource(String type) {
        StackResource resource = new StackResource();
        resource.setLogicalId("Pool");
        resource.setResourceType(type);
        return resource;
    }

    private static ProvisionContext context(String priorPhysicalId) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(call -> JsonNodes.asText(call.getArgument(0)));
        when(engine.resolveNode(any())).thenAnswer(call -> call.getArgument(0));
        when(engine.resolveNodeOmittingNoValue(any())).thenAnswer(call -> call.getArgument(0));
        when(engine.resolveStringList(any())).thenAnswer(call ->
                ((JsonNode) call.getArgument(0)).valueStream().map(JsonNodes::asText).toList());
        return new ProvisionContext(engine, REGION, "000000000000", "stack", priorPhysicalId);
    }
}
