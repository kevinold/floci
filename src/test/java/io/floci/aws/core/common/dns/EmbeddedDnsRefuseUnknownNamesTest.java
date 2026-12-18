package io.floci.aws.core.common.dns;

import io.floci.aws.config.AwsEndpointSpoofing;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.testing.ParallelLocks;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * floci.dns.refuse-unknown-names: the listener the containers Floci launches resolve through answers the names Floci
 * holds and refuses every other one, so no lookup reaches an upstream resolver. A fake upstream counts the queries
 * that would have left.
 */
@ResourceLock(ParallelLocks.PORTS)
class EmbeddedDnsRefuseUnknownNamesTest {

    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();
    private static final String OUTSIDE_NAME = "outside.example.com";

    private final AtomicInteger upstreamQueries = new AtomicInteger();
    private Vertx vertx;
    private DatagramSocket upstream;
    private io.vertx.core.datagram.DatagramSocket server;

    @BeforeEach
    void startFakeUpstream() throws Exception {
        vertx = Vertx.vertx();
        upstream = new DatagramSocket(0, LOOPBACK);
        Thread answering = new Thread(() -> {
            try {
                while (true) {
                    DatagramPacket query = new DatagramPacket(new byte[512], 512);
                    upstream.receive(query);
                    upstreamQueries.incrementAndGet();
                    byte[] reply = Arrays.copyOf(query.getData(), query.getLength());
                    reply[2] |= (byte) 0x80; // a response with no answer records
                    upstream.send(new DatagramPacket(reply, reply.length, query.getAddress(), query.getPort()));
                }
            } catch (Exception closed) {
                // the test is over
            }
        });
        answering.setDaemon(true);
        answering.start();
    }

    @AfterEach
    void stop() throws Exception {
        upstream.close();
        try {
            if (server != null) {
                server.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            }
        } finally {
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void refusingAnswersAwsNamesAndRefusesEveryOtherNameWithoutForwardingIt() throws Exception {
        int port = containerListener(true);

        ByteBuffer aws = exchange(port, "sts.us-east-1.amazonaws.com", 0x1111);
        assertEquals(0, aws.getShort(2) & 0x000F, "NOERROR");
        assertEquals(1, aws.getShort(6), "one answer");
        byte[] address = new byte[4];
        aws.get(aws.limit() - 4, address);
        assertArrayEquals(LOOPBACK.getAddress(), address, "the AWS name resolves to Floci");

        ByteBuffer outside = exchange(port, OUTSIDE_NAME, 0x2222);
        assertEquals((short) 0x2222, outside.getShort(0));
        assertEquals(5, outside.getShort(2) & 0x000F, "REFUSED");
        assertEquals(0, outside.getShort(6), "no answer");

        Thread.sleep(300); // a forward would have reached the upstream by now
        assertEquals(0, upstreamQueries.get(), "nothing was forwarded");
    }

    @Test
    void byDefaultAnOutsideNameIsForwardedToTheUpstream() throws Exception {
        int port = containerListener(false);

        ByteBuffer outside = exchange(port, OUTSIDE_NAME, 0x3333);

        assertEquals((short) 0x3333, outside.getShort(0));
        assertEquals(0, outside.getShort(2) & 0x000F, "the upstream's answer, passed back");
        assertEquals(1, upstreamQueries.get());
        assertEquals(0, exchange(port, "sts.us-east-1.amazonaws.com", 0x4444).getShort(2) & 0x000F);
        assertEquals(1, upstreamQueries.get(), "a name Floci holds is never forwarded");
    }

    /** The containers' listener on the loopback, its only upstream the fake one; returns its port. */
    private int containerListener(boolean refuseUnknownNames) throws Exception {
        EmbeddedDnsServer dns = new EmbeddedDnsServer(List.copyOf(AwsEndpointSpoofing.endpointSuffixes()));
        dns.prepare(config(refuseUnknownNames));
        dns.forwardTo(List.of(LOOPBACK.getHostAddress()), upstream.getLocalPort());
        server = dns.listen(vertx, LOOPBACK.getHostAddress(), 0)
                .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        return server.localAddress().port();
    }

    private static EmulatorConfig config(boolean refuseUnknownNames) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.hostname()).thenReturn(Optional.empty());
        when(config.dns().extraSuffixes()).thenReturn(Optional.empty());
        when(config.dns().containerFallbackServers()).thenReturn(List.of());
        when(config.dns().refuseUnknownNames()).thenReturn(refuseUnknownNames);
        return config;
    }

    private static ByteBuffer exchange(int port, String name, int transactionId) throws Exception {
        try (DatagramSocket client = new DatagramSocket(0, LOOPBACK)) {
            client.setSoTimeout(5000);
            byte[] query = DnsTestQuery.query(name, 1, transactionId);
            client.send(new DatagramPacket(query, query.length, LOOPBACK, port));
            DatagramPacket reply = new DatagramPacket(new byte[512], 512);
            client.receive(reply);
            return ByteBuffer.wrap(reply.getData(), 0, reply.getLength());
        }
    }
}
