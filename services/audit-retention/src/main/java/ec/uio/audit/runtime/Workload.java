package ec.uio.audit.runtime;

import ec.uio.audit.domain.Retention.Owner;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import java.security.cert.X509Certificate;
import java.util.Locale;

final class Workload implements ServerInterceptor {
    static final Context.Key<String> ID = Context.key("workload");

    private final boolean qa;

    Workload(boolean qa) { this.qa = qa; }

    boolean permits(String identity, String method) {
        return !qa || ("MS_01".equals(identity) && ("Read".equals(method) || "Append".equals(method)));
    }

    @Override
    public <Q, S> ServerCall.Listener<Q> interceptCall(ServerCall<Q, S> call, Metadata headers,
                                                      ServerCallHandler<Q, S> next) {
        String identity = null;
        try {
            var session = call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION);
            if (session != null && session.getPeerCertificates()[0] instanceof X509Certificate cert
                    && cert.getSubjectAlternativeNames() != null) {
                for (var name : cert.getSubjectAlternativeNames()) {
                    if (!Integer.valueOf(6).equals(name.get(0))) continue;
                    if (identity != null) throw new IllegalArgumentException();
                    String uri = name.get(1).toString();
                    if (uri.equals("spiffe://uio/backup-custodian")) identity = "BACKUP_CUSTODIAN";
                    else if (uri.matches("spiffe://uio/ms-(0[1-9]|10)")) {
                        identity = Owner.valueOf(uri.substring(uri.lastIndexOf('/') + 1)
                                .toUpperCase(Locale.ROOT).replace('-', '_')).name();
                    } else throw new IllegalArgumentException();
                }
            }
        } catch (java.security.cert.CertificateParsingException | javax.net.ssl.SSLPeerUnverifiedException
                 | IllegalArgumentException invalid) {
            identity = null;
        }
        if (identity != null && permits(identity, call.getMethodDescriptor().getBareMethodName())) {
            return Contexts.interceptCall(Context.current().withValue(ID, identity), call, headers, next);
        }
        call.close(Status.UNAUTHENTICATED, new Metadata());
        return new ServerCall.Listener<>() {};
    }
}
