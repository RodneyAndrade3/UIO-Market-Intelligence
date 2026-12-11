package ec.uio.geography.adapters.in;

import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import javax.net.ssl.SSLPeerUnverifiedException;

record WorkloadIdentity(String allowedSan) implements ServerInterceptor {
    @Override
    public <Q, S> ServerCall.Listener<Q> interceptCall(ServerCall<Q, S> call, Metadata headers,
                                                       ServerCallHandler<Q, S> next) {
        try {
            var session = call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION);
            if (session != null && session.getPeerCertificates()[0] instanceof X509Certificate certificate) {
                var names = certificate.getSubjectAlternativeNames();
                if (names != null && names.stream().anyMatch(name ->
                        Integer.valueOf(6).equals(name.get(0)) && allowedSan.equals(name.get(1)))) {
                    return next.startCall(call, headers);
                }
            }
        } catch (CertificateParsingException | SSLPeerUnverifiedException ignored) {
            // Return the same response for failed peer identities.
        }
        call.close(Status.UNAUTHENTICATED.withDescription("UNTRUSTED_WORKLOAD"), new Metadata());
        return new ServerCall.Listener<>() {};
    }
}
