package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;
import software.amazon.awssdk.services.ssm.SsmClient;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.floci.aws.testing.CfnRequests.cfn;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/** A nested stack that finished its update is rolled back when a nested stack after it fails. */
@QuarkusTest
class CloudFormationNestedStackRollbackIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @InjectSpy
    SsmService ssmService;

    /** Names the root stack, the template bucket, and the parameter and the table of the first nested stack. */
    private final String name = "nested-rollback-" + UUID.randomUUID().toString().substring(0, 8);
    private DynamoDbClient dynamoDb;
    private SsmClient ssm;

    /** The clients are built here, as the test port is not known yet when the class is constructed. */
    @BeforeEach
    void createClientsAndBucket() {
        dynamoDb = AwsTestClients.create(DynamoDbClient.builder(), ACCOUNT, Region.US_EAST_1);
        ssm = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.US_EAST_1);
        given().when().put("/" + name).then().statusCode(200);
    }

    @AfterEach
    void deleteStackAndBucket() {
        cfn("DeleteStack", name).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStackDeleted(name);
        for (String template : List.of("first", "middle", "second")) {
            given().when().delete("/" + name + "/" + template + ".json");
        }
        given().when().delete("/" + name);
        dynamoDb.close();
        ssm.close();
    }

    /** {@code first} is a child of the root stack; {@code middle} is one too, and holds {@code first}. */
    @ParameterizedTest
    @ValueSource(strings = {"first", "middle"})
    void aFailedNestedStackRollsBackTheOneBeforeIt(String firstChild) {
        upload("first", firstTemplate("before", true));
        upload("middle", template(nested("First", "first", "")));
        upload("second", template(parameter("Second", "-second", "before")));
        String root = template(nested("Child", firstChild, "") + ", " + nested("Second", "second", "\"DependsOn\": \"Child\", "));
        create(root);
        dynamoDb.putItem(r -> r.tableName(name).item(Map.of("id", AttributeValue.fromS("kept"))));

        upload("first", firstTemplate("after", false));
        upload("second", template(parameter("Second", "-second", "after") + CfnStackWaits.failingResourceAfter("Second")));
        update(root);

        assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(name).status());
        String child = nestedStackId(name, "Child");
        String first = "middle".equals(firstChild) ? nestedStackId(child, "First") : child;
        for (String stack : List.of(child, first, nestedStackId(name, "Second"))) {
            assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stack).status(), stack);
        }
        assertEquals(firstTemplate("before", true), deployedTemplate(first));
        assertEquals("before", ssmValue());
        assertEquals(1, dynamoDb.scan(r -> r.tableName(name)).count(), "the table the update removed keeps its item");

        upload("second", template(parameter("Second", "-second", "after")));
        update(root);
        for (String stack : List.of(name, child, first)) {
            assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stack).status(), stack);
        }
        assertEquals("after", ssmValue());
        assertThrows(ResourceNotFoundException.class, () -> dynamoDb.describeTable(r -> r.tableName(name)));
    }

    @Test
    void continuingTheParentRollbackContinuesTheNestedOne() {
        upload("first", firstTemplate("before", true));
        create(template(nested("Child", "first", "")));
        AtomicBoolean failing = new AtomicBoolean(true);
        doAnswer(invocation -> {
            if (failing.get()) {
                throw new AwsException("InternalServerError", "simulated restore failure", 500);
            }
            return invocation.callRealMethod();
        }).when(ssmService).restoreParameter(any(), any(), any(), any(), any(), any(), any(), any(), any());
        upload("first", firstTemplate("after", true));
        update(template(nested("Child", "first", "") + CfnStackWaits.failingResourceAfter("Child")));

        CfnStackWaits.StackState failed = CfnStackWaits.awaitTerminal(name);
        assertEquals("UPDATE_ROLLBACK_FAILED", failed.status());
        assertTrue(failed.reason().contains("[Child]"), failed.reason());
        assertEquals("UPDATE_ROLLBACK_FAILED", CfnStackWaits.awaitTerminal(nestedStackId(name, "Child")).status());

        failing.set(false);
        CfnStackWaits.continueUpdateRollback(name, null);
        CfnStackWaits.awaitStatus(name, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("UPDATE_ROLLBACK_COMPLETE",
                CfnStackWaits.awaitTerminal(nestedStackId(name, "Child")).status());
        assertEquals("before", ssmValue());
    }

    private void create(String template) {
        cfn("CreateStack", name).formParam("TemplateBody", template).when().post("/").then().statusCode(200);
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(name).status());
    }

    private void update(String template) {
        cfn("UpdateStack", name).formParam("TemplateBody", template).when().post("/").then().statusCode(200);
    }

    private void upload(String key, String template) {
        given().contentType("application/json").body(template)
                .when().put("/" + name + "/" + key + ".json").then().statusCode(200);
    }

    private String ssmValue() {
        return ssm.getParameter(r -> r.name(name)).parameter().value();
    }

    private String firstTemplate(String value, boolean withTable) {
        return template(parameter("Parameter", "", value) + (withTable ? """
                , "Table": {"Type": "AWS::DynamoDB::Table", "Properties": {"TableName": "%s",
                  "BillingMode": "PAY_PER_REQUEST", "KeySchema": [{"AttributeName": "id", "KeyType": "HASH"}],
                  "AttributeDefinitions": [{"AttributeName": "id", "AttributeType": "S"}]}}""".formatted(name) : ""));
    }

    private String nested(String logicalId, String key, String attributes) {
        return """
                "%s": {"Type": "AWS::CloudFormation::Stack", %s"Properties": {
                  "TemplateURL": "http://localhost/%s/%s.json"}}""".formatted(logicalId, attributes, name, key);
    }

    private String parameter(String logicalId, String suffix, String value) {
        return """
                "%s": {"Type": "AWS::SSM::Parameter", "Properties": {
                  "Name": "%s%s", "Type": "String", "Value": "%s"}}""".formatted(logicalId, name, suffix, value);
    }

    private static String template(String resources) {
        return "{\"Resources\": {" + resources + "}}";
    }

    private static String nestedStackId(String stack, String logicalId) {
        String xml = cfn("DescribeStackResources", stack).when().post("/").then().statusCode(200).extract().asString();
        return XmlParser.extractPairs(xml, "member", "LogicalResourceId", "PhysicalResourceId").get(logicalId);
    }

    private static String deployedTemplate(String stack) {
        String xml = cfn("GetTemplate", stack).when().post("/").then().statusCode(200).extract().asString();
        return XmlParser.extractFirst(xml, "TemplateBody", null);
    }
}
