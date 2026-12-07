package io.temporal.serviceclient;

import io.grpc.Attributes;
import io.grpc.ClientTransportFilter;
import io.grpc.Grpc;
import io.grpc.netty.shaded.io.netty.handler.ssl.OpenSslSession;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SSLSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Reports non-preferred key exchange without preventing connections to classical-only peers. */
final class TlsKeyExchangeWarning extends ClientTransportFilter {
  private static final Logger log = LoggerFactory.getLogger(TlsKeyExchangeWarning.class);
  private static final String PREFERRED_GROUP = "X25519MLKEM768";

  // Channels reconnect periodically; avoid repeating the same warning on every connection.
  private final AtomicBoolean warned = new AtomicBoolean();

  @Override
  public Attributes transportReady(Attributes transportAttrs) {
    SSLSession session = transportAttrs.get(Grpc.TRANSPORT_ATTR_SSL_SESSION);
    // SSLSession has no provider-independent API for the negotiated group. An unknown group is
    // not evidence of classical key exchange.
    if (session instanceof OpenSslSession) {
      String group = ((OpenSslSession) session).getNamedGroup();
      if (group != null
          && !group.isEmpty()
          && !PREFERRED_GROUP.equals(group)
          && warned.compareAndSet(false, true)) {
        log.warn(
            "TLS negotiated key-exchange group {} instead of the preferred hybrid post-quantum"
                + " group {}. Check TLS provider settings and server/TLS terminator support.",
            group,
            PREFERRED_GROUP);
      }
    }
    return transportAttrs;
  }
}
