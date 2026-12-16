package io.floci.aws.services.lambda;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;
import software.amazon.awssdk.services.lambda.model.LambdaException;
import software.amazon.awssdk.services.lambda.model.PublishLayerVersionResponse;

import java.io.IOException;
import java.net.URI;
import java.util.UUID;

import static io.floci.aws.services.lambda.LambdaLayerFixtures.publishLayerVersion;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * "To use a layer in another account, the owner of that account must grant your account permission in a resource-based
 * policy" (Lambda Developer Guide, adding layers). Without IAM enforcement too, a function takes another account's
 * layer version once its owner has granted it, and is refused as AWS refuses it before that.
 */
@QuarkusTest
class LambdaSharedLayerIntegrationTest {

    private static final String OWNER = "111122223333";
    private static final String USER = "444455556666";
    private static final String STRANGER = "777788889999";

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    LambdaLayerService layers;

    @Inject
    DockerClient docker;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = "shared-tools-" + UUID.randomUUID().toString().substring(0, 8);
    private LambdaClient owner;
    private LambdaClient user;
    private PublishLayerVersionResponse layer;
    private String arn;

    @BeforeEach
    void publish() throws IOException {
        owner = client(OWNER);
        user = client(USER);
        layer = publishLayerVersion(owner, name, OWNER, Region.US_EAST_1, endpoint, cleanup);
        arn = layer.layerVersionArn();
    }

    @AfterEach
    void close() {
        owner.close();
        user.close();
    }

    @Test
    void aFunctionTakesAnotherAccountsLayerOnceItsOwnerGrantsThatAccount() throws IOException {
        assertRefused(user);
        grant("user", USER);

        assertEquals(arn, createFunction(user));
        try (LambdaClient stranger = client(STRANGER)) {
            assertRefused(stranger);
        }
    }

    @Test
    void aLayerGrantedToEveryoneIsReadWithItsContent() throws IOException {
        grant("everyone", "*");

        assertEquals(layer.content().codeSha256(),
                user.getLayerVersionByArn(r -> r.arn(arn)).content().codeSha256());
        assertEquals(arn, createFunction(user));
    }

    @Test
    void aFunctionKeepsTheLayerAfterTheGrantIsRemovedButNoNewOneTakesIt() throws IOException {
        grant("user", USER);
        createFunction(user);
        owner.removeLayerVersionPermission(r -> r.layerName(name).versionNumber(layer.version()).statementId("user"));

        assertRefused(user);
        assertNotNull(layers.resolveLayerByArnForAccount(arn, USER, "us-east-1"), "the layer a new container mounts");
    }

    @Test
    void aGrantIsToReadTheLayerNotToManageIt() {
        grant("everyone", "*");
        String layerArn = layer.layerArn();

        LambdaException refused = assertThrows(LambdaException.class, () -> user.addLayerVersionPermission(
                r -> r.layerName(layerArn).versionNumber(layer.version()).statementId("mine")
                        .action("lambda:GetLayerVersion").principal(USER)));
        assertEquals(404, refused.statusCode());
        user.deleteLayerVersion(r -> r.layerName(layerArn).versionNumber(layer.version()));
        assertEquals(arn, owner.getLayerVersion(r -> r.layerName(name).versionNumber(layer.version())).layerVersionArn());
    }

    @Test
    void aGrantToAnOrganizationIsNotReadAsAGrantToEveryone() throws IOException {
        owner.addLayerVersionPermission(r -> r.layerName(name).versionNumber(layer.version()).statementId("org")
                .action("lambda:GetLayerVersion").principal("*").organizationId("o-exampleorgid"));

        assertRefused(user);
    }

    @Test
    void aFunctionRunsWithAModuleOnlyTheSharedLayerHas() throws IOException {
        Assumptions.assumeTrue(dockerAvailable(), "running a function needs Docker");
        grant("user", USER);
        String function = "imports-" + name;
        byte[] code = LambdaLayerFixtures.archive("handler.py",
                "import shared\n\ndef handler(event, context):\n    return {'fromLayer': shared.VALUE}\n");
        user.createFunction(r -> r.functionName(function).runtime("python3.13").handler("handler.handler")
                .role("arn:aws:iam::" + USER + ":role/r").timeout(30).layers(arn)
                .code(c -> c.zipFile(SdkBytes.fromByteArray(code))));
        try {
            InvokeResponse response = user.invoke(r -> r.functionName(function));

            assertNull(response.functionError(), () -> response.payload().asUtf8String());
            assertEquals("{\"fromLayer\": 1}", response.payload().asUtf8String());
        } finally {
            user.deleteFunction(r -> r.functionName(function));
        }
    }

    private boolean dockerAvailable() {
        try {
            docker.pingCmd().exec();
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void grant(String statementId, String principal) {
        owner.addLayerVersionPermission(r -> r.layerName(name).versionNumber(layer.version()).statementId(statementId)
                .action("lambda:GetLayerVersion").principal(principal));
    }

    /** Creates a function with the layer and returns the layer ARN it reports. */
    private String createFunction(LambdaClient client) throws IOException {
        String function = "layered-" + UUID.randomUUID().toString().substring(0, 8);
        SdkBytes code = SdkBytes.fromByteArray(LambdaLayerFixtures.layerArchive());
        String attached = client.createFunction(r -> r.functionName(function).runtime("python3.12")
                .handler("handler.handler").role("arn:aws:iam::" + USER + ":role/r").layers(arn)
                .code(c -> c.zipFile(code))).layers().getFirst().arn();
        client.deleteFunction(r -> r.functionName(function));
        return attached;
    }

    private void assertRefused(LambdaClient client) {
        LambdaException refused = assertThrows(LambdaException.class, () -> createFunction(client));
        assertEquals(403, refused.statusCode());
        assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
    }

    private LambdaClient client(String account) {
        return AwsTestClients.create(LambdaClient.builder(), account, Region.US_EAST_1, endpoint);
    }
}
