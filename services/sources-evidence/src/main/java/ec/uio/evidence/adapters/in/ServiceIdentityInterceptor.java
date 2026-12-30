package ec.uio.evidence.adapters.in;

import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import java.security.cert.X509Certificate;
import java.util.Set;

/** TLS validates the chain and client certificate; this additionally authorizes the workload SAN. */
public final class ServiceIdentityInterceptor implements ServerInterceptor {
    private final Set<String> identities;
    public ServiceIdentityInterceptor(String... identities) { this.identities = Set.of(identities); }
    @Override public <Q, S> ServerCall.Listener<Q> interceptCall(ServerCall<Q, S> call, Metadata headers,
                                                                ServerCallHandler<Q, S> next) {
        try {
            var session = call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION);
            if (session != null && session.getPeerCertificates()[0] instanceof X509Certificate certificate) {
                var names = certificate.getSubjectAlternativeNames();
                if (names != null && names.stream().anyMatch(name -> Integer.valueOf(6).equals(name.get(0))
                        && identities.contains(name.get(1)))) return next.startCall(call, headers);
            }
        } catch (java.security.cert.CertificateParsingException | javax.net.ssl.SSLPeerUnverifiedException ignored) {
            // Never disclose certificate details.
        }
        call.close(Status.UNAUTHENTICATED.withDescription("Untrusted workload"), new Metadata());
        return new ServerCall.Listener<>() {};
    }
}
