package ec.uio.suppliers.adapters.in;

import java.util.UUID;

final class RpcId {
    private RpcId() { }

    static UUID parse(String value) {
        UUID result = UUID.fromString(value);
        if (!result.toString().equalsIgnoreCase(value)) throw new IllegalArgumentException("Invalid UUID");
        return result;
    }
}
