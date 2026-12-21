package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.cloudfront.CloudFrontService;
import io.floci.aws.services.cloudfront.model.CachePolicy;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.iam.IamClient;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

/**
 * Each row proves that rollback restores a resource's previous configuration after an in-place update.
 * Any property the update adds must be gone again after rollback.
 */
@QuarkusTest
class CloudFormationRollbackReplayIntegrationTest {
    @InjectSpy
    CloudFrontService cloudFrontService;
    @InjectSpy
    LambdaService lambdaService;

    private static final String TEMPLATE = """
            {"Resources": {
              "Subject": {"Type": "%s", "Properties": %s}%s%s
            }}
            """;

    @ParameterizedTest(name = "{0}")
    @MethodSource("resources")
    void failedUpdateRestoresPreviousConfiguration(
            String resourceType, String beforeProperties, String updateProperties, String supportingResources,
            Function<String, ?> readConfiguration, String addedValue) {
        String stackName = "rollback-" + resourceType.replace("::", "-") + "-" + Long.toString(System.nanoTime(), 36);
        try (CloudFormationClient cfn =
                     AwsTestClients.create(CloudFormationClient.builder(), "000000000000", Region.US_EAST_1)) {
            String createTemplate = TEMPLATE.formatted(resourceType, beforeProperties, supportingResources, "");
            CfnStackWaits.createStack(cfn, stackName, createTemplate, "CREATE_COMPLETE");
            try {
                String physicalId = CfnRequests.physicalIdUnauthenticated(stackName, "Subject");
                Object originalConfiguration = readConfiguration.apply(physicalId);
                assertNotNull(originalConfiguration, "Original configuration");

                String updateTemplate = TEMPLATE.formatted(resourceType, updateProperties, supportingResources,
                        CfnStackWaits.failingResourceAfter("Subject"));
                CfnStackWaits.updateStack(cfn, stackName, updateTemplate, "UPDATE_ROLLBACK_COMPLETE");

                assertTrue(cfn.describeStackEvents(request -> request.stackName(stackName)).stackEvents()
                        .reversed().stream()
                        .takeWhile(event -> !"UPDATE_ROLLBACK_IN_PROGRESS".equals(event.resourceStatusAsString()))
                        .anyMatch(event -> "Subject".equals(event.logicalResourceId())
                                && physicalId.equals(event.physicalResourceId())
                                && "UPDATE_COMPLETE".equals(event.resourceStatusAsString())),
                        "The resource reached UPDATE_COMPLETE before the rollback");
                assertEquals(physicalId, CfnRequests.physicalIdUnauthenticated(stackName, "Subject"));
                assertEquals(originalConfiguration, readConfiguration.apply(physicalId), "Restored configuration");

                CfnStackWaits.updateStack(cfn, stackName,
                        TEMPLATE.formatted(resourceType, updateProperties, supportingResources, ""), "UPDATE_COMPLETE");
                assertTrue(readConfiguration.apply(CfnRequests.physicalIdUnauthenticated(stackName, "Subject"))
                        .toString().contains(addedValue), "The update without a failure applies " + addedValue);
            } finally {
                CfnStackWaits.deleteStack(cfn, stackName);
            }
        }
    }

    /** Every CDK stack carries one, and its value changes with the constructs in use. */
    @Test
    void cdkMetadataDoesNotStopARollback() {
        String stackName = "rollback-cdk-metadata-" + Long.toString(System.nanoTime(), 36);
        String metadata = "{\"Analytics\": \"v2:deflate64:%s\"}";
        try (CloudFormationClient cfn =
                     AwsTestClients.create(CloudFormationClient.builder(), "000000000000", Region.US_EAST_1)) {
            CfnStackWaits.createStack(cfn, stackName,
                    TEMPLATE.formatted("AWS::CDK::Metadata", metadata.formatted("one"), "", ""), "CREATE_COMPLETE");
            try {
                String physicalId = CfnRequests.physicalIdUnauthenticated(stackName, "Subject");
                CfnStackWaits.updateStack(cfn, stackName, TEMPLATE.formatted("AWS::CDK::Metadata",
                        metadata.formatted("two"), "", CfnStackWaits.failingResourceAfter("Subject")), "UPDATE_ROLLBACK_COMPLETE");
                assertEquals(physicalId, CfnRequests.physicalIdUnauthenticated(stackName, "Subject"));
            } finally {
                CfnStackWaits.deleteStack(cfn, stackName);
            }
        }
    }

    @Test
    void rollbackRestoresResourcesInTheReverseOfTheUpdateOrder() {
        String stackName = "rollback-order-" + Long.toString(System.nanoTime(), 36);
        String template = """
                {"Conditions": {"UseControl": {"Fn::Equals": ["%s", "on"]}}, "Resources": {
                  "Dist": {"Type": "AWS::CloudFront::Distribution", "Properties": {"DistributionConfig": {
                    "Enabled": true,
                    "Origins": [{"Id": "o", "DomainName": "b.s3.amazonaws.com", "S3OriginConfig": {"OriginAccessIdentity": ""},
                      "OriginAccessControlId": {"Fn::If": ["UseControl", {"Ref": "Control"}, {"Ref": "AWS::NoValue"}]}}],
                    "DefaultCacheBehavior": {"TargetOriginId": "o", "ViewerProtocolPolicy": "allow-all"}}}},
                  "Control": {"Type": "AWS::CloudFront::OriginAccessControl", "Properties": {"OriginAccessControlConfig": {
                    "Name": {"Ref": "AWS::StackName"}, "SigningProtocol": "sigv4", "SigningBehavior": "always",
                    "OriginAccessControlOriginType": "%s"}}}%s
                }}
                """;
        try (CloudFormationClient cfn =
                     AwsTestClients.create(CloudFormationClient.builder(), "000000000000", Region.US_EAST_1)) {
            CfnStackWaits.createStack(cfn, stackName, template.formatted("on", "s3", ""), "CREATE_COMPLETE");
            try {
                String failing = CfnStackWaits.failingResourceAfter("Control")
                        .replace("\"Control\"", "[\"Dist\", \"Control\"]");
                CfnStackWaits.updateStack(cfn, stackName, template.formatted("off", "lambda", failing),
                        "UPDATE_ROLLBACK_COMPLETE");
                String controlId = CfnRequests.physicalIdUnauthenticated(stackName, "Control");
                assertTrue(cloudFrontConfiguration("distribution", "DistributionConfig")
                        .apply(CfnRequests.physicalIdUnauthenticated(stackName, "Dist")).toString().contains(controlId),
                        "Distribution uses the control again");
                assertTrue(cloudFrontConfiguration("origin-access-control", "OriginAccessControlConfig")
                        .apply(controlId).toString().contains("text=s3"), "Control type restored");
            } finally {
                CfnStackWaits.deleteStack(cfn, stackName);
            }
        }
    }

    @ParameterizedTest(name = "delete of the new object fails: {0}")
    @ValueSource(booleans = {false, true})
    void rollbackFailsWhenTheOriginalWasDeletedAfterItsUpdate(boolean newObjectDeleteFails) {
        String stackName = "rollback-gone-" + Long.toString(System.nanoTime(), 36);
        Object[] row = resources().findFirst().orElseThrow().get();
        AtomicBoolean deleted = new AtomicBoolean();
        AtomicBoolean deleteFailed = new AtomicBoolean();
        doAnswer(call -> {
            if (newObjectDeleteFails && deleted.get() && deleteFailed.compareAndSet(false, true)) {
                throw new IllegalStateException("delete of the new object fails once");
            }
            return call.callRealMethod();
        }).when(cloudFrontService).deleteCachePolicy(anyString(), any());
        doAnswer(call -> {
            Object updated = call.callRealMethod();
            if (!deleted.get()) {
                cloudFrontService.deleteCachePolicy(call.getArgument(0), ((CachePolicy) updated).getEtag());
                deleted.set(true);
            }
            return updated;
        }).when(cloudFrontService).updateCachePolicy(anyString(), anyString(), any());
        try (CloudFormationClient cfn =
                     AwsTestClients.create(CloudFormationClient.builder(), "000000000000", Region.US_EAST_1)) {
            CfnStackWaits.createStack(cfn, stackName, TEMPLATE.formatted(row[0], row[1], "", ""), "CREATE_COMPLETE");
            try {
                String template = TEMPLATE.formatted(row[0], row[2], "", CfnStackWaits.failingResourceAfter("Subject"));
                cfn.updateStack(request -> request.stackName(stackName).templateBody(template));
                CfnStackWaits.StackState result = CfnStackWaits.awaitTerminal(stackName);
                assertTrue(deleted.get(), "The original was deleted after its update");
                assertEquals("UPDATE_ROLLBACK_FAILED", result.status(), "Rollback to a deleted original");
                assertEquals(newObjectDeleteFails, deleteFailed.get(), "The delete of the new object failed once");
            } finally {
                CfnStackWaits.deleteStack(cfn, stackName);
            }
            assertTrue(cloudFrontService.listCachePolicies(null, 1000).stream()
                    .noneMatch(policy -> stackName.equals(policy.getName())), "No policy of the stack is left");
        }
    }

    private static final String FUNCTION_TEMPLATE = """
            {"Resources": {"Subject": {"Type": "AWS::Lambda::Function", "Properties": {
              "Runtime": "nodejs22.x", "Handler": "index.handler", "Role": "arn:aws:iam::000000000000:role/r",
              "Code": %s%s}}}}
            """;
    private static final String INLINE_CODE = "{\"ZipFile\": \"exports.handler = async () => 'before';\"}";
    private static final String CONFIGURATION_CHANGE =
            ", \"MemorySize\": 256, \"Environment\": {\"Variables\": {\"STAGE\": \"new\"}}";

    /**
     * One update changes a function's configuration and its code, and the code step fails after the
     * configuration step succeeded. The stack reports the function rolled back, so its configuration
     * must be the one from before the update.
     */
    @Test
    void aCodeChangeThatFailsAfterTheConfigurationChangedRestoresTheConfiguration() {
        String stackName = "rollback-code-" + Long.toString(System.nanoTime(), 36);
        String code = putCode(stackName, "not a zip".getBytes(StandardCharsets.UTF_8));
        try (CloudFormationClient cfn =
                     AwsTestClients.create(CloudFormationClient.builder(), "000000000000", Region.US_EAST_1)) {
            CfnStackWaits.createStack(cfn, stackName, FUNCTION_TEMPLATE.formatted(INLINE_CODE, ""), "CREATE_COMPLETE");
            try {
                String name = CfnRequests.physicalIdUnauthenticated(stackName, "Subject");
                Map<?, ?> original = functionConfiguration().apply(name);

                CfnStackWaits.updateStack(cfn, stackName, FUNCTION_TEMPLATE.formatted(code, CONFIGURATION_CHANGE),
                        "UPDATE_ROLLBACK_COMPLETE");

                List<StackEvent> events = cfn.describeStackEvents(request -> request.stackName(stackName))
                        .stackEvents();
                assertTrue(events.stream().anyMatch(event -> "Subject".equals(event.logicalResourceId())
                        && "UPDATE_FAILED".equals(event.resourceStatusAsString())), "The function's update failed");
                assertTrue(events.stream().anyMatch(event -> "Subject".equals(event.logicalResourceId())
                        && "UPDATE_COMPLETE".equals(event.resourceStatusAsString())
                        && "Resource update rolled back".equals(event.resourceStatusReason())),
                        "The stack reports the function rolled back");
                Map<?, ?> restored = functionConfiguration().apply(name);
                assertEquals(original.get("CodeSha256"), restored.get("CodeSha256"), "Code after the rollback");
                assertEquals(original, restored, "Configuration after the rollback");
            } finally {
                CfnStackWaits.deleteStack(cfn, stackName);
            }
        }
    }

    @Test
    void theSameUpdateWithValidCodeAppliesBothTheCodeAndTheConfiguration() {
        String stackName = "rollback-code-valid-" + Long.toString(System.nanoTime(), 36);
        String code = putCode(stackName, zip("exports.handler = async () => 'after';"));
        try (CloudFormationClient cfn =
                     AwsTestClients.create(CloudFormationClient.builder(), "000000000000", Region.US_EAST_1)) {
            CfnStackWaits.createStack(cfn, stackName, FUNCTION_TEMPLATE.formatted(INLINE_CODE, ""), "CREATE_COMPLETE");
            try {
                String name = CfnRequests.physicalIdUnauthenticated(stackName, "Subject");
                Map<?, ?> original = functionConfiguration().apply(name);

                CfnStackWaits.updateStack(cfn, stackName, FUNCTION_TEMPLATE.formatted(code, CONFIGURATION_CHANGE),
                        "UPDATE_COMPLETE");

                Map<?, ?> updated = functionConfiguration().apply(name);
                assertEquals(256, updated.get("MemorySize"), "Memory after the update");
                assertEquals(Map.of("Variables", Map.of("STAGE", "new")), updated.get("Environment"),
                        "Environment after the update");
                assertNotEquals(original.get("CodeSha256"), updated.get("CodeSha256"), "Code after the update");
            } finally {
                CfnStackWaits.deleteStack(cfn, stackName);
            }
        }
    }

    /**
     * The rollback's own attempt to put the configuration back fails: the stack must end
     * UPDATE_ROLLBACK_FAILED without reporting the function rolled back, and a ContinueUpdateRollback
     * puts the configuration back once it can.
     */
    @Test
    void aConfigurationThatCannotBePutBackFailsTheRollback() {
        String stackName = "rollback-code-stuck-" + Long.toString(System.nanoTime(), 36);
        String code = putCode(stackName, "not a zip".getBytes(StandardCharsets.UTF_8));
        try (CloudFormationClient cfn =
                     AwsTestClients.create(CloudFormationClient.builder(), "000000000000", Region.US_EAST_1)) {
            CfnStackWaits.createStack(cfn, stackName, FUNCTION_TEMPLATE.formatted(INLINE_CODE, ""), "CREATE_COMPLETE");
            try {
                String name = CfnRequests.physicalIdUnauthenticated(stackName, "Subject");
                Map<?, ?> original = functionConfiguration().apply(name);
                AtomicInteger configurationCalls = new AtomicInteger();
                doAnswer(call -> {
                    if (configurationCalls.incrementAndGet() == 2) {
                        throw new IllegalStateException("putting the configuration back fails once");
                    }
                    return call.callRealMethod();
                }).when(lambdaService).updateFunctionConfiguration(anyString(), anyString(), any());

                CfnStackWaits.updateStack(cfn, stackName, FUNCTION_TEMPLATE.formatted(code, CONFIGURATION_CHANGE),
                        "UPDATE_ROLLBACK_FAILED");

                List<StackEvent> rollbackEvents = cfn.describeStackEvents(request -> request.stackName(stackName))
                        .stackEvents().stream()
                        .takeWhile(event -> !"UPDATE_ROLLBACK_IN_PROGRESS".equals(event.resourceStatusAsString()))
                        .filter(event -> "Subject".equals(event.logicalResourceId()))
                        .toList();
                assertEquals(2, configurationCalls.get(), "The update's configuration call and the rollback's");
                assertTrue(rollbackEvents.stream().anyMatch(event -> "UPDATE_FAILED".equals(event.resourceStatusAsString())),
                        "The function's rollback failed");
                assertTrue(rollbackEvents.stream().noneMatch(event ->
                        "Resource update rolled back".equals(event.resourceStatusReason())),
                        "The stack does not report the function rolled back");

                cfn.continueUpdateRollback(request -> request.stackName(stackName));
                CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_ROLLBACK_COMPLETE");
                assertEquals(original, functionConfiguration().apply(name), "Configuration after the retry");
            } finally {
                CfnStackWaits.deleteStack(cfn, stackName);
            }
        }
    }

    /** Puts {@code body} in a new bucket for the stack and returns a function {@code Code} naming it. */
    private static String putCode(String stackName, byte[] body) {
        String bucket = stackName + "-code";
        given().put("/" + bucket).then().statusCode(200);
        given().body(body).put("/" + bucket + "/code.zip").then().statusCode(200);
        return "{\"S3Bucket\": \"" + bucket + "\", \"S3Key\": \"code.zip\"}";
    }

    private static byte[] zip(String handlerSource) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("index.js"));
            zip.write(handlerSource.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    private static Stream<Arguments> resources() {
        String cachePolicy = """
                {"CachePolicyConfig": {
                  "Name": {"Ref": "AWS::StackName"},
                  "DefaultTTL": %d,
                  "MinTTL": 0,
                  "MaxTTL": 300,
                  "ParametersInCacheKeyAndForwardedToOrigin": {
                    "EnableAcceptEncodingGzip": false,
                    "CookiesConfig": {"CookieBehavior": "none"},
                    "HeadersConfig": {"HeaderBehavior": "none"},
                    "QueryStringsConfig": {"QueryStringBehavior": "none"}
                  }%s
                }}""";
        String distribution = """
                {"DistributionConfig": {
                  "Enabled": true,
                  "Comment": "%s",
                  "Origins": [{
                    "Id": "origin",
                    "DomainName": "origin.example.test",
                    "CustomOriginConfig": {"OriginProtocolPolicy": "https-only"}
                  }],
                  "DefaultCacheBehavior": {
                    "TargetOriginId": "origin",
                    "ViewerProtocolPolicy": "redirect-to-https"
                  }%s
                }}""";
        String keyGroup = """
                {"KeyGroupConfig": {
                  "Name": {"Fn::Sub": "${AWS::StackName}%s"},
                  "Items": [{"Ref": "Key"}]%s
                }}""";
        String publicKey = """
                {"PublicKeyConfig": {
                  "Name": {"Ref": "AWS::StackName"},
                  "CallerReference": {"Ref": "AWS::StackName"},
                  "EncodedKey": "-----BEGIN PUBLIC KEY-----\\nMFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEtPINCE+SWDStHthVbH3EANZmV0Sd\\n\
                Uk8h257ywg6Q5zz7ker4BZdT4wI2bO+f8qxqDVl7UWnUPZs5oe6pbf/5aw==\\n-----END PUBLIC KEY-----\\n"%s
                }}""";
        String keyResource = """
                , "Key": {"Type": "AWS::CloudFront::PublicKey", "Properties": %s}
                """.formatted(publicKey.formatted(""));
        String originAccessControl = """
                {"OriginAccessControlConfig": {
                  "Name": {"Ref": "AWS::StackName"},
                  "SigningProtocol": "sigv4",
                  "OriginAccessControlOriginType": "s3",
                  "SigningBehavior": "%s"%s
                }}""";
        String originRequestPolicy = """
                {"OriginRequestPolicyConfig": {
                  "Name": {"Ref": "AWS::StackName"},
                  "HeadersConfig": {"HeaderBehavior": "none"},
                  "QueryStringsConfig": {"QueryStringBehavior": "none"},
                  "CookiesConfig": {"CookieBehavior": "%s"}%s
                }}""";
        String responseHeadersPolicy = """
                {"ResponseHeadersPolicyConfig": {
                  "Name": {"Ref": "AWS::StackName"},
                  "SecurityHeadersConfig": {"ContentTypeOptions": {"Override": %s}}%s
                }}""";

        String function = """
                {"Runtime": "nodejs22.x", "Handler": "index.handler", "Role": "arn:aws:iam::000000000000:role/r",
                 "Code": {"ZipFile": "exports.handler = async () => '%s';"}%s}""";
        String functionResource = """
                , "Fn": {"Type": "AWS::Lambda::Function", "Properties": %s}
                """.formatted(function.formatted("target", ""));
        String permission = """
                {"FunctionName": {"Ref": "Fn"}, "Action": "lambda:InvokeFunction", "Principal": "%s"%s}""";
        String policy = """
                {"PolicyName": {"Ref": "AWS::StackName"}, "Roles": [{"Ref": "First"}%s], "PolicyDocument": {
                  "Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "%s", "Resource": "*"}]}}""";
        String role = """
                , "%s": {"Type": "AWS::IAM::Role", "Properties": {
                  "RoleName": {"Fn::Sub": "${AWS::StackName}-%s"}, "AssumeRolePolicyDocument": {
                    "Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "sts:AssumeRole",
                      "Principal": {"Service": "lambda.amazonaws.com"}}]}}}
                """;
        String schema = """
                {"ApiId": {"Fn::GetAtt": ["Api", "ApiId"]}, "Definition": "type Query { before: String %s }"}""";
        String api = """
                , "Api": {"Type": "AWS::AppSync::GraphQLApi", "Properties": {
                  "Name": {"Ref": "AWS::StackName"}, "AuthenticationType": "API_KEY"}}
                """;

        String addedComment = ", \"Comment\": \"added\"";
        return Stream.of(
                Arguments.of("AWS::CloudFront::CachePolicy",
                        cachePolicy.formatted(30, ""),
                        cachePolicy.formatted(60, addedComment),
                        "", cloudFrontConfiguration("cache-policy", "CachePolicyConfig"), "added"),
                Arguments.of("AWS::CloudFront::Distribution",
                        distribution.formatted("before", ""),
                        distribution.formatted("after", ", \"DefaultRootObject\": \"index.html\""),
                        "", cloudFrontConfiguration("distribution", "DistributionConfig"), "index.html"),
                Arguments.of("AWS::CloudFront::KeyGroup",
                        keyGroup.formatted("", ""),
                        keyGroup.formatted("-updated", addedComment),
                        keyResource, cloudFrontConfiguration("key-group", "KeyGroupConfig"), "added"),
                Arguments.of("AWS::CloudFront::OriginAccessControl",
                        originAccessControl.formatted("always", ""),
                        originAccessControl.formatted("never", ", \"Description\": \"added\""),
                        "", cloudFrontConfiguration("origin-access-control", "OriginAccessControlConfig"), "added"),
                Arguments.of("AWS::CloudFront::OriginRequestPolicy",
                        originRequestPolicy.formatted("none", ""),
                        originRequestPolicy.formatted("all", addedComment),
                        "", cloudFrontConfiguration("origin-request-policy", "OriginRequestPolicyConfig"), "added"),
                Arguments.of("AWS::CloudFront::PublicKey",
                        publicKey.formatted(""),
                        publicKey.formatted(addedComment),
                        "", cloudFrontConfiguration("public-key", "PublicKeyConfig"), "added"),
                Arguments.of("AWS::CloudFront::ResponseHeadersPolicy",
                        responseHeadersPolicy.formatted(true, ""),
                        responseHeadersPolicy.formatted(false, addedComment),
                        "", cloudFrontConfiguration("response-headers-policy", "ResponseHeadersPolicyConfig"), "added"),
                Arguments.of("AWS::Lambda::Function",
                        function.formatted("before", ""),
                        function.formatted("after", """
                                , "Description": "added", "MemorySize": 256, "Timeout": 30, "Architectures": ["arm64"],
                                "Environment": {"Variables": {"STAGE": "new"}}, "RecursiveLoop": "Allow",
                                "ReservedConcurrentExecutions": 5, "Tags": [{"Key": "team", "Value": "new"}]"""),
                        "", functionConfiguration(), "added"),
                Arguments.of("AWS::Lambda::Permission",
                        permission.formatted("events.amazonaws.com", ""),
                        permission.formatted("s3.amazonaws.com", ", \"SourceAccount\": \"000000000000\""),
                        functionResource, functionPolicy(), "SourceAccount"),
                Arguments.of("AWS::IAM::Policy",
                        policy.formatted("", "s3:GetObject"),
                        policy.formatted(", {\"Ref\": \"Second\"}", "s3:PutObject"),
                        role.formatted("First", "first") + role.formatted("Second", "second"),
                        rolePolicies(), "PutObject"),
                Arguments.of("AWS::AppSync::GraphQLSchema",
                        schema.formatted(""), schema.formatted("added: String"), api, graphqlSchema(), "added"));
    }

    /** What GetFunction and GetFunctionRecursionConfig report, without what every update changes. */
    private static Function<String, Map<String, Object>> functionConfiguration() {
        return name -> {
            JsonPath function = given().get("/2015-03-31/functions/" + name)
                    .then().statusCode(200).extract().jsonPath();
            Map<String, Object> result = new TreeMap<>(function.<String, Object>getMap("Configuration"));
            result.keySet().removeAll(Set.of("LastModified", "RevisionId"));
            result.put("Tags", String.valueOf(function.<Object>get("Tags")));
            result.put("Concurrency", String.valueOf(function.<Object>get("Concurrency")));
            result.put("RecursiveLoop", given().get("/2024-08-31/functions/" + name + "/recursion-config")
                    .then().statusCode(200).extract().path("RecursiveLoop"));
            return result;
        };
    }

    private static Function<String, String> functionPolicy() {
        return permissionId -> given()
                .get("/2015-03-31/functions/" + permissionId.substring(0, permissionId.indexOf('|')) + "/policy")
                .then().statusCode(200).extract().path("Policy");
    }

    /** The inline policy on each of the two roles; the second has it only while the update is in place. */
    private static Function<String, Object> rolePolicies() {
        return policyName -> {
            try (IamClient iam = AwsTestClients.create(IamClient.builder(), "000000000000", Region.AWS_GLOBAL)) {
                return Stream.of("first", "second").map(role -> policyName + "-" + role)
                        .flatMap(role -> iam.listRolePolicies(r -> r.roleName(role)).policyNames().stream()
                                .map(name -> role + URLDecoder.decode(iam.getRolePolicy(
                                        r -> r.roleName(role).policyName(name)).policyDocument(), StandardCharsets.UTF_8)))
                        .toList();
            }
        };
    }

    private static Function<String, String> graphqlSchema() {
        return schemaId -> given().queryParam("format", "SDL")
                .get("/v1/apis/" + schemaId.replace("GraphQLSchema", "") + "/schema")
                .then().statusCode(200).extract().asString();
    }

    private static Function<String, XmlParser.XmlElement> cloudFrontConfiguration(String path, String configElement) {
        return physicalId -> {
            String xml = given().get("/2020-05-31/" + path + "/" + physicalId)
                    .then().statusCode(200).extract().asString();
            return XmlParser.extractElementTree(xml, configElement);
        };
    }
}
