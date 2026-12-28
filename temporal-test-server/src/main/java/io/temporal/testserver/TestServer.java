package io.temporal.testserver;

import com.google.common.annotations.VisibleForTesting;
import io.grpc.*;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.temporal.internal.testservice.*;
import java.io.Closeable;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class TestServer {
  private static final Logger log = LoggerFactory.getLogger(TestServer.class);

  /**
   * The default is to listen only loopback, so other hosts can't connect.
   */
  public static final String DEFAULT_IP = "127.0.0.1";

  public static void main(String[] args) throws IOException {
    Integer port = null;
    boolean enableTimeSkipping = false;
    String ip = DEFAULT_IP;

    // we can't continue doing this. If there is at least one more flag or parameter we should
    // incorporate a framework like picocli
    for (int i = 0; i < args.length; i++) {
      String arg = args[i];
      if ("--enable-time-skipping".equalsIgnoreCase(arg)) {
        enableTimeSkipping = true;
      } else if ("--ip".equalsIgnoreCase(arg)) {
        if (i + 1 >= args.length) {
          printUsage("Missing value for --ip");
          return;
        }
        ip = args[++i];
      } else if (arg.startsWith("-") || port != null) {
        printUsage("Unknown flag " + arg);
        return;
      } else {
        port = Integer.parseInt(arg);
      }
    }
    if (port == null) {
      printUsage(null);
      return;
    }
    PortBoundTestServer server = createPortBoundServer(ip, port, !enableTimeSkipping);
    Runtime.getRuntime().addShutdownHook(new Thread(server::close));
  }

  private static void printUsage(String error) {
    if (error != null) {
      System.err.println(error);
    }
    System.err.println("Usage: <command> <port> <flags>");
    System.err.println("Flags:");
    System.err.println("--enable-time-skipping - to enable time skipping on start");
    System.err.println(
        "--ip <address> - address to listen on, default "
            + DEFAULT_IP
            + "; use 0.0.0.0 to accept connections from other hosts (e.g. in Docker)");
  }

  /**
   * Creates an out-of-process rather than in-process server, and does not set up a client. Useful,
   * for example, if you want to use the test service from other SDKs. Listens on {@link
   * #DEFAULT_IP} only.
   *
   * @param port the port to listen on
   */
  public static PortBoundTestServer createPortBoundServer(int port) {
    return createPortBoundServer(port, true);
  }

  /**
   * Creates an out-of-process rather than in-process server, and does not set up a client. Useful,
   * for example, if you want to use the test service from other SDKs. Listens on {@link
   * #DEFAULT_IP} only.
   *
   * @param lockTimeSkipping true if the time skipping should be locked (disabled) by default after
   *     creation of the server. To make test server behave like a real one in respect to time, this
   *     flag should be {@code true}.
   * @param port the port to listen on
   */
  public static PortBoundTestServer createPortBoundServer(int port, boolean lockTimeSkipping) {
    return createPortBoundServer(DEFAULT_IP, port, lockTimeSkipping);
  }

  /**
   * Creates an out-of-process rather than in-process server, and does not set up a client. Useful,
   * for example, if you want to use the test service from other SDKs.
   *
   * @param ip the address to listen on, e.g. {@link #DEFAULT_IP} or {@code 0.0.0.0} for all
   *     interfaces
   * @param port the port to listen on
   * @param lockTimeSkipping true if the time skipping should be locked (disabled) by default after
   *     creation of the server. To make test server behave like a real one in respect to time, this
   *     flag should be {@code true}.
   */
  public static PortBoundTestServer createPortBoundServer(
      String ip, int port, boolean lockTimeSkipping) {
    TestServicesStarter testServicesStarter = new TestServicesStarter(lockTimeSkipping, 0);
    try {
      ServerBuilder<?> serverBuilder =
          NettyServerBuilder.forAddress(
              new InetSocketAddress(ip, port), InsecureServerCredentials.create());
      GRPCServerHelper.registerServicesAndHealthChecks(
          testServicesStarter.getServices(), serverBuilder);
      Server outOfProcessServer = serverBuilder.build().start();
      return new PortBoundTestServer(testServicesStarter, outOfProcessServer);
    } catch (IOException e) {
      throw new RuntimeException(e);
    }
  }

  /**
   * @return created in-memory service
   */
  public static InProcessTestServer createServer() {
    return createServer(true, 0);
  }

  /**
   * @param lockTimeSkipping true if the time skipping should be locked (disabled) by default after
   *     creation of the server. To make test server behave like a real one in respect to time, this
   *     flag should be {@code true}.
   * @return created in-memory service
   */
  public static InProcessTestServer createServer(boolean lockTimeSkipping) {
    return createServer(lockTimeSkipping, 0);
  }

  /**
   * @param lockTimeSkipping true if the time skipping should be locked (disabled) by default after
   *     creation of the server
   * @param initialTimeMillis initial timestamp for the test server, {@link
   *     System#currentTimeMillis()} will be used if 0.
   * @return created in-memory service
   */
  public static InProcessTestServer createServer(boolean lockTimeSkipping, long initialTimeMillis) {
    TestServicesStarter testServicesStarter =
        new TestServicesStarter(lockTimeSkipping, initialTimeMillis);
    InProcessGRPCServer inProcessServer =
        new InProcessGRPCServer(testServicesStarter.getServices());
    return new InProcessTestServer(testServicesStarter, inProcessServer);
  }

  public static final class InProcessTestServer implements Closeable {
    private final TestServicesStarter testServicesStarter;
    private final InProcessGRPCServer inProcessServer;

    private InProcessTestServer(
        TestServicesStarter testServicesStarter, InProcessGRPCServer inProcessServer) {
      this.testServicesStarter = testServicesStarter;
      this.inProcessServer = inProcessServer;
    }

    /**
     * TODO should be removed after moving registerDelayedCallback into Test Service API.
     * WorkflowService instance shouldn't be called directly.
     */
    @Deprecated
    public TestWorkflowService getWorkflowService() {
      return testServicesStarter.getWorkflowService();
    }

    @VisibleForTesting
    TestServicesStarter getStarter() {
      return testServicesStarter;
    }

    public ManagedChannel getChannel() {
      return inProcessServer.getChannel();
    }

    @Override
    public void close() {
      if (inProcessServer != null) {
        log.info("Shutting down in-process gRPC server");
        inProcessServer.shutdown();
        inProcessServer.awaitTermination(5, TimeUnit.SECONDS);
      }

      log.info("Shutting down gRPC Services");
      testServicesStarter.close();
    }
  }

  public static final class PortBoundTestServer implements Closeable {
    private final TestServicesStarter testServicesStarter;
    private final Server outOfProcessServer;

    private PortBoundTestServer(
        TestServicesStarter testServicesStarter, Server outOfProcessServer) {
      this.testServicesStarter = testServicesStarter;
      this.outOfProcessServer = outOfProcessServer;
    }

    @Override
    public void close() {
      try {
        if (outOfProcessServer != null) {
          log.info("Shutting down port-bind gRPC server");
          outOfProcessServer.shutdown();
          if (!outOfProcessServer.awaitTermination(5, TimeUnit.SECONDS)) {
            log.warn("Fail to shutdown the server in time (5s)");
          }
        }

        log.info("Shutting down gRPC Services");
        testServicesStarter.close();

        if (outOfProcessServer != null) {
          outOfProcessServer.shutdownNow();
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        log.debug("shutdown interrupted", e);
      }
    }
  }
}
