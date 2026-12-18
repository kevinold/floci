package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.CfnRequests.cfn;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** A function in a nested stack that finished its update runs its previous code after the next nested stack fails. */
@QuarkusTest
class CloudFormationNestedLambdaRollbackIntegrationTest {

    private final String name = "nested-lambda-" + UUID.randomUUID().toString().substring(0, 8);

    @AfterEach
    void deleteStackAndBucket() {
        cfn("DeleteStack", name).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStackDeleted(name);
        List.of("first-1", "first-2", "second-1", "second-2", "second-3")
                .forEach(key -> given().when().delete("/" + name + "/" + key + ".json"));
        given().when().delete("/" + name);
    }

    @Test
    void theFunctionOfTheFirstNestedStackGetsItsPreviousCodeBack() {
        given().when().put("/" + name).then().statusCode(200);
        upload("first-1", function("before", 128));
        upload("second-1", parameter("before", ""));
        cfn("CreateStack", name).formParam("TemplateBody", root("first-1", "second-1")).when().post("/")
                .then().statusCode(200);
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(name).status());
        JsonPath before = configuration();

        upload("first-2", function("after", 256));
        upload("second-2", parameter("after", CfnStackWaits.failingResourceAfter("Parameter")));
        cfn("UpdateStack", name).formParam("TemplateBody", root("first-2", "second-2")).when().post("/")
                .then().statusCode(200);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(name).status());
        assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(firstStackId()).status());
        assertEquals(before.getString("CodeSha256"), configuration().getString("CodeSha256"));
        assertEquals(before.getInt("MemorySize"), configuration().getInt("MemorySize"));

        upload("second-3", parameter("after", ""));
        cfn("UpdateStack", name).formParam("TemplateBody", root("first-2", "second-3")).when().post("/")
                .then().statusCode(200);
        assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(name).status());
        assertNotEquals(before.getString("CodeSha256"), configuration().getString("CodeSha256"));
    }

    /** Each version of a nested template at its own key, as CDK names a template by its hash. */
    private String root(String first, String second) {
        return """
                {"Resources": {
                  "First": {"Type": "AWS::CloudFormation::Stack", "Properties": {
                    "TemplateURL": "http://localhost/%1$s/%2$s.json"}},
                  "Second": {"Type": "AWS::CloudFormation::Stack", "DependsOn": "First", "Properties": {
                    "TemplateURL": "http://localhost/%1$s/%3$s.json"}}}}""".formatted(name, first, second);
    }

    private JsonPath configuration() {
        return given().get("/2015-03-31/functions/" + name + "/configuration")
                .then().statusCode(200).extract().jsonPath();
    }

    private String firstStackId() {
        String xml = cfn("DescribeStackResources", name).when().post("/").then().statusCode(200).extract().asString();
        return XmlParser.extractPairs(xml, "member", "LogicalResourceId", "PhysicalResourceId").get("First");
    }

    private String function(String value, int memory) {
        return """
                {"Resources": {"Function": {"Type": "AWS::Lambda::Function", "Properties": {
                  "FunctionName": "%s", "Runtime": "nodejs22.x", "Handler": "index.handler", "MemorySize": %d,
                  "Role": "arn:aws:iam::000000000000:role/r",
                  "Code": {"ZipFile": "exports.handler = async () => '%s';"}}}}}""".formatted(name, memory, value);
    }

    private String parameter(String value, String extraResources) {
        return """
                {"Resources": {"Parameter": {"Type": "AWS::SSM::Parameter", "Properties": {
                  "Name": "%s", "Type": "String", "Value": "%s"}}%s}}""".formatted(name, value, extraResources);
    }

    private void upload(String key, String template) {
        given().contentType("application/json").body(template)
                .when().put("/" + name + "/" + key + ".json").then().statusCode(200);
    }
}
