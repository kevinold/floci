package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CognitoIdentityPoolCfnIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";
    private static final String TEMPLATE = """
            {"Resources": {
              "Users": {"Type": "AWS::Cognito::UserPool"},
              "Client": {"Type": "AWS::Cognito::UserPoolClient", "Properties": {"UserPoolId": {"Ref": "Users"}}},
              "Pool": {"Type": "AWS::Cognito::IdentityPool", "Properties": {
                "AllowUnauthenticatedIdentities": %s,
                "SupportedLoginProviders": {},
                "IdentityPoolTags": [{"Key": "team", "Value": "orders"}],
                "CognitoIdentityProviders": [{"ClientId": {"Ref": "Client"},
                  "ProviderName": {"Fn::Join": ["", ["cognito-idp.", {"Ref": "AWS::Region"}, ".",
                    {"Ref": "AWS::URLSuffix"}, "/", {"Ref": "Users"}]]}}]}},
              "Roles": {"Type": "AWS::Cognito::IdentityPoolRoleAttachment", "Properties": {
                "IdentityPoolId": {"Ref": "Pool"},
                "Roles": {"authenticated": "%s"},
                "RoleMappings": {"web": {"Type": "Token", "AmbiguousRoleResolution": "AuthenticatedRole",
                  "IdentityProvider": {"Fn::Join": [":", ["users.example.com", {"Ref": "Client"}]]}}}}}%s},
             "Outputs": {"Ref": {"Value": {"Ref": "Pool"}}, "Id": {"Value": {"Fn::GetAtt": ["Pool", "Id"]}},
                         "Name": {"Value": {"Fn::GetAtt": ["Pool", "Name"]}},
                         "UserPool": {"Value": {"Ref": "Users"}}, "Client": {"Value": {"Ref": "Client"}}}}""";

    @BeforeAll
    static void configureAwsContentTypes() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aStackCreatesUpdatesRollsBackAndDeletesARealPoolWithItsRoles() {
        String stack = "identity-pool-" + Long.toString(System.nanoTime(), 36);
        CfnRequests.deploy("CreateStack", stack, TEMPLATE.formatted(true, role("first"), ""), CFN_AUTH,
                "CREATE_COMPLETE");
        Map<String, String> outputs = outputs(stack);
        String poolId = outputs.get("Ref");
        assertTrue(poolId.matches("us-east-1:[0-9a-f-]{36}"), poolId);
        assertEquals(poolId, outputs.get("Id"));

        JsonPath created = identity("DescribeIdentityPool", poolId).statusCode(200).extract().jsonPath();
        assertEquals(outputs.get("Name"), created.getString("IdentityPoolName"));
        assertTrue(created.getBoolean("AllowUnauthenticatedIdentities"));
        assertEquals("orders", created.getString("IdentityPoolTags.team"));
        assertEquals(outputs.get("Client"), created.getString("CognitoIdentityProviders[0].ClientId"));
        assertTrue(created.getString("CognitoIdentityProviders[0].ProviderName")
                .endsWith("/" + outputs.get("UserPool")));
        JsonPath roles = identity("GetIdentityPoolRoles", poolId).statusCode(200).extract().jsonPath();
        assertEquals(role("first"), roles.getString("Roles.authenticated"));
        assertEquals("Token",
                roles.getString("RoleMappings.'users.example.com:" + outputs.get("Client") + "'.Type"));

        CfnRequests.deploy("UpdateStack", stack, TEMPLATE.formatted(false, role("second"), ""), CFN_AUTH,
                "UPDATE_COMPLETE");
        assertEquals(outputs, outputs(stack));
        identity("DescribeIdentityPool", poolId).body("AllowUnauthenticatedIdentities", equalTo(false));
        identity("GetIdentityPoolRoles", poolId).body("Roles.authenticated", equalTo(role("second")));

        CfnRequests.deploy("UpdateStack", stack, TEMPLATE.formatted(true, role("third"),
                CfnStackWaits.failingResourceAfter("Roles")), CFN_AUTH, "UPDATE_ROLLBACK_COMPLETE");
        identity("DescribeIdentityPool", poolId).body("AllowUnauthenticatedIdentities", equalTo(false))
                .body("IdentityPoolName", equalTo(outputs.get("Name")));
        identity("GetIdentityPoolRoles", poolId).body("Roles.authenticated", equalTo(role("second")));

        CfnStackWaits.deleteStack(stack, CFN_AUTH);
        CfnStackWaits.awaitStackDeleted(stack, CFN_AUTH);
        identity("DescribeIdentityPool", poolId).statusCode(404)
                .body("__type", equalTo("ResourceNotFoundException"));
    }

    private static String role(String name) {
        return "arn:aws:iam::000000000000:role/" + name;
    }

    private static Map<String, String> outputs(String stack) {
        XmlPath described = CfnRequests.describe(stack, CFN_AUTH);
        return Stream.of("Ref", "Id", "Name", "UserPool", "Client")
                .collect(Collectors.toMap(Function.identity(), key -> CfnRequests.output(described, key)));
    }

    private static ValidatableResponse identity(String action, String poolId) {
        return given().header("X-Amz-Target", "AWSCognitoIdentityService." + action)
                .contentType("application/x-amz-json-1.1")
                .body("{\"IdentityPoolId\": \"" + poolId + "\"}").when().post("/").then();
    }
}
