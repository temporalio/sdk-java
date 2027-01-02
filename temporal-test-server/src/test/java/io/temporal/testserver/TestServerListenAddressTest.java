package io.temporal.testserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.StatusRuntimeException;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthCheckResponse;
import io.grpc.health.v1.HealthGrpc;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import org.junit.Before;
import org.junit.Test;

/**
 * Checks which addresses a port-bound test server can be reached on. "Another host" is simulated by
 * dialing one of this machine's own non-loopback addresses: a server listening on 127.0.0.1 only
 * refuses that connection exactly as it would refuse a connection from another machine.
 */
public class TestServerListenAddressTest {

  private static final String LOOPBACK = "127.0.0.1";

  private String nonLoopback;
  private int port;

  @Before
  public void setUp() throws IOException {
    nonLoopback = findNonLoopbackIPv4Address();
    assumeTrue("this machine has no non-loopback IPv4 address", nonLoopback != null);
    try (ServerSocket socket = new ServerSocket(0)) {
      port = socket.getLocalPort();
    }
  }

  @Test
  public void defaultListensOnLoopbackOnly() {
    try (TestServer.PortBoundTestServer ignored = TestServer.createPortBoundServer(port, true)) {
      assertTrue("reachable via loopback", isServing(LOOPBACK));
      assertFalse("reachable via " + nonLoopback, isServing(nonLoopback));
    }
  }

  @Test
  public void wildcardListensOnAllAddresses() {
    try (TestServer.PortBoundTestServer ignored =
        TestServer.createPortBoundServer("0.0.0.0", port, true)) {
      assertTrue("reachable via loopback", isServing(LOOPBACK));
      assertTrue("reachable via " + nonLoopback, isServing(nonLoopback));
    }
  }

  @Test
  public void specificAddressListensOnThatAddressOnly() {
    try (TestServer.PortBoundTestServer ignored =
        TestServer.createPortBoundServer(nonLoopback, port, true)) {
      assertFalse("reachable via loopback", isServing(LOOPBACK));
      assertTrue("reachable via " + nonLoopback, isServing(nonLoopback));
    }
  }

  /** Makes a gRPC health check to {@code host:port}; false if the connection is refused. */
  private boolean isServing(String host) {
    ManagedChannel channel = ManagedChannelBuilder.forAddress(host, port).usePlaintext().build();
    try {
      HealthCheckResponse response =
          HealthGrpc.newBlockingStub(channel)
              .withDeadlineAfter(5, TimeUnit.SECONDS)
              .check(HealthCheckRequest.getDefaultInstance());
      assertEquals(HealthCheckResponse.ServingStatus.SERVING, response.getStatus());
      return true;
    } catch (StatusRuntimeException e) {
      return false;
    } finally {
      channel.shutdownNow();
    }
  }

  /**
   * Finds a non-loopback IPv4 address of this machine that it can connect to itself on. Some
   * interfaces, such as VPN tunnels, have addresses that local connections cannot reach, so each
   * candidate is checked with a plain socket first.
   */
  private static String findNonLoopbackIPv4Address() throws SocketException {
    for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
      if (!nic.isUp() || nic.isLoopback()) {
        continue;
      }
      for (InetAddress address : Collections.list(nic.getInetAddresses())) {
        if (address instanceof Inet4Address
            && !address.isLoopbackAddress()
            && !address.isLinkLocalAddress()
            && canConnectToSelf(address)) {
          return address.getHostAddress();
        }
      }
    }
    return null;
  }

  private static boolean canConnectToSelf(InetAddress address) {
    try (ServerSocket server = new ServerSocket(0, 1, address);
        Socket client = new Socket()) {
      client.connect(new InetSocketAddress(address, server.getLocalPort()), 1000);
      return true;
    } catch (IOException e) {
      return false;
    }
  }
}
