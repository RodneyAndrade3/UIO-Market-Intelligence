package ec.uio.accountsaccess.adapters.out;

/** The deployment selects the grant domain and the mTLS endpoint as a single unit. */
public enum AuditTarget {
    LOCAL("127.0.0.1"),
    QA("audit-retention.uio-qa.internal");

    private final String host;

    AuditTarget(String host) {
        this.host = host;
    }

    public String host() { return host; }

    static AuditTarget resolve(String environment, String host, int port) {
        if ("local".equals(environment) && LOCAL.host.equals(host) && port > 0 && port <= 65535) return LOCAL;
        if ("qa".equals(environment) && QA.host.equals(host) && port == 9091) return QA;
        throw new IllegalArgumentException("Invalid audit target");
    }
}
