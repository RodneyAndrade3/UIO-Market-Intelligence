package ec.uio.prices.domain;

import java.util.UUID;

public record Revision(UUID priceId, UUID productId, long revision, UUID commandId, Price price) { }
