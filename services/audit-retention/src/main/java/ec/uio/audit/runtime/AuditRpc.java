package ec.uio.audit.runtime;

import com.google.protobuf.Message;
import ec.uio.contracts.audit.v1.Ack;
import ec.uio.contracts.audit.v1.AuditRetentionGrpc;
import ec.uio.contracts.audit.v1.Expiry;
import ec.uio.contracts.audit.v1.Fact;
import ec.uio.contracts.audit.v1.Grant;
import ec.uio.contracts.audit.v1.Progress;
import ec.uio.contracts.audit.v1.Receipt;
import ec.uio.contracts.audit.v1.RecordEntry;
import ec.uio.contracts.audit.v1.Restriction;
import ec.uio.contracts.audit.v1.Scope;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.time.DateTimeException;
import java.util.function.Supplier;

final class AuditRpc extends AuditRetentionGrpc.AuditRetentionImplBase {
    private final Journal audit;
    private final Journal suppression;

    AuditRpc(Journal audit, Journal suppression) {
        this.audit = audit;
        this.suppression = suppression;
    }

    @Override public void append(Fact request, StreamObserver<Ack> out) {
        write(out, audit, RecordEntry.newBuilder().setFact(request));
    }

    @Override public void read(Grant request, StreamObserver<Fact> out) {
        reply(out, () -> {
            require("MS_01");
            validate(request);
            return audit.execute((view, at) -> view.read(request));
        });
    }

    @Override public void plan(Restriction request, StreamObserver<Ack> out) {
        write(out, suppression, RecordEntry.newBuilder().setPlan(request));
    }

    @Override public void acknowledge(Receipt request, StreamObserver<Ack> out) {
        write(out, suppression, RecordEntry.newBuilder().setReceipt(request));
    }

    @Override public void confirmExpiry(Expiry request, StreamObserver<Ack> out) {
        write(out, suppression, RecordEntry.newBuilder().setExpiry(request));
    }

    @Override public void status(Scope request, StreamObserver<Progress> out) {
        reply(out, () -> {
            require("MS_02");
            validate(request);
            return suppression.execute((view, at) -> view.status(request));
        });
    }

    private static void require(String identity) {
        if (!identity.equals(Workload.ID.get())) throw new SecurityException();
    }

    private static void validate(Message request) {
        if (!request.getUnknownFields().asMap().isEmpty()) throw new IllegalArgumentException();
        for (var field : request.getAllFields().values()) {
            if (field instanceof Message nested) validate(nested);
        }
    }

    private static void write(StreamObserver<Ack> out, Journal db, RecordEntry.Builder event) {
        reply(out, () -> {
            String actor = Workload.ID.get();
            if (actor == null) throw new SecurityException();
            validate(event.build());
            return db.execute((view, at) -> {
                view.record(event.setRecordedAt(at.toString()).setAuthenticatedProducer(actor).build());
                return Ack.getDefaultInstance();
            });
        });
    }

    private static <T> void reply(StreamObserver<T> out, Supplier<T> operation) {
        try {
            out.onNext(operation.get());
            out.onCompleted();
        } catch (SecurityException denied) {
            out.onError(Status.NOT_FOUND.asRuntimeException());
        } catch (DateTimeException | IllegalArgumentException invalid) {
            out.onError(Status.INVALID_ARGUMENT.asRuntimeException());
        } catch (IllegalStateException conflict) {
            out.onError(Status.FAILED_PRECONDITION.asRuntimeException());
        } catch (Journal.Unavailable unavailable) {
            out.onError(Status.UNAVAILABLE.asRuntimeException());
        }
    }
}
