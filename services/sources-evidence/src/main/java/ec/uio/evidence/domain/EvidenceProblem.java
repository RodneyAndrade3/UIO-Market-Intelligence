package ec.uio.evidence.domain;

public final class EvidenceProblem extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public enum Kind { INVALID, NOT_FOUND, DENIED, CONFLICT, TOO_LARGE, UNAVAILABLE }

    private final Kind kind;

    public EvidenceProblem(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }

    public static EvidenceProblem invalid(String message) {
        return new EvidenceProblem(Kind.INVALID, message);
    }

    public static EvidenceProblem hidden() {
        return new EvidenceProblem(Kind.NOT_FOUND, "Resource not found");
    }

    public static EvidenceProblem conflict(String message) {
        return new EvidenceProblem(Kind.CONFLICT, message);
    }
}
