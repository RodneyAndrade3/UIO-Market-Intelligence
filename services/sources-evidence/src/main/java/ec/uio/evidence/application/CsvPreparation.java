package ec.uio.evidence.application;

import ec.uio.evidence.domain.EvidenceProblem;
import ec.uio.evidence.domain.EvidenceValue;
import ec.uio.evidence.domain.EvidenceValue.Establishment;
import ec.uio.evidence.domain.EvidenceValue.Price;
import ec.uio.evidence.domain.EvidenceValue.Supplier;
import ec.uio.evidence.domain.EvidenceValue.TaxStatus;
import ec.uio.evidence.domain.EvidenceValue.Type;
import ec.uio.evidence.domain.Records.ImportRow;
import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVRecord;

public final class CsvPreparation {
    public static final int MAX_BYTES = 5_000_000;

    private CsvPreparation() {
    }

    public static List<ImportRow> parse(Type type, byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw EvidenceProblem.invalid("CSV file is required");
        }
        if (bytes.length > MAX_BYTES) {
            throw new EvidenceProblem(EvidenceProblem.Kind.TOO_LARGE, "CSV exceeds 5 MB");
        }

        String csv;
        try {
            csv = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException error) {
            return List.of(new ImportRow(1, null, "CSV must be UTF-8"));
        }
        if (csv.startsWith("\uFEFF")) {
            csv = csv.substring(1);
        }

        List<String> columns = columns(type);
        var rows = new ArrayList<ImportRow>();
        int line = 1;
        try (var parser = CSVFormat.RFC4180.parse(new StringReader(csv))) {
            var iterator = parser.iterator();
            var header = iterator.hasNext() ? iterator.next().toList() : List.<String>of();
            if (type == Type.PRICE && header.size() == columns.size() + 2) {
                columns = new ArrayList<>(columns);
                columns.add("category");
                columns.add("characteristics");
            }
            if (!header.equals(columns)) {
                return List.of(new ImportRow(1, null, "Expected header: " + String.join(",", columns)));
            }
            while (true) {
                line = Math.toIntExact(parser.getCurrentLineNumber()) + 1;
                if (!iterator.hasNext()) {
                    break;
                }
                if (rows.size() == maxRows(type)) {
                    rows.add(new ImportRow(line, null, "CSV batch exceeds " + maxRows(type) + " rows"));
                    break;
                }
                CSVRecord record = iterator.next();
                rows.add(parseRow(type, columns.size(), record, line));
            }
        } catch (IOException | java.io.UncheckedIOException error) {
            rows.add(new ImportRow(line, null, "Malformed CSV record"));
        }
        if (rows.isEmpty()) {
            return List.of(new ImportRow(line, null, "CSV contains no data rows"));
        }
        return List.copyOf(rows);
    }

    private static int maxRows(Type type) {
        return switch (type) {
            case ESTABLISHMENT -> 50;
            case PRICE -> 1000;
            case SUPPLIER -> 100;
        };
    }

    private static List<String> columns(Type type) {
        return switch (type) {
            case ESTABLISHMENT -> List.of("name", "activity", "address", "latitude", "longitude");
            case PRICE -> List.of("product", "presentation", "quantity", "unit", "currency", "amount",
                    "unknownReason", "establishmentId", "promotion", "taxStatus");
            case SUPPLIER -> List.of("name", "input", "location", "coverage", "contactReference", "unit",
                    "minimumQuantity", "currency", "amount", "unknownReason", "validThrough", "delivery", "conditions");
        };
    }

    private static ImportRow parseRow(Type type, int count, CSVRecord row, int line) {
        if (row.size() != count) {
            return new ImportRow(line, null, "Wrong number of columns");
        }
        try {
            EvidenceValue value = switch (type) {
                case ESTABLISHMENT -> new EvidenceValue(new Establishment(row.get(0), row.get(1), row.get(2),
                        decimal(row.get(3)), decimal(row.get(4))), null, null);
                case PRICE -> new EvidenceValue(null, new Price(row.get(0), row.get(1), decimal(row.get(2)),
                        row.get(3), row.get(4), decimal(row.get(5)), row.get(6), UUID.fromString(row.get(7)),
                        booleanValue(row.get(8)), TaxStatus.valueOf(row.get(9)),
                        count == 12 ? row.get(10) : null, count == 12 ? row.get(11) : null), null);
                case SUPPLIER -> new EvidenceValue(null, null, new Supplier(row.get(0), row.get(1), row.get(2),
                        row.get(3), row.get(4), row.get(5), decimal(row.get(6)), row.get(7), decimal(row.get(8)),
                        row.get(9), date(row.get(10)), row.get(11), row.get(12)));
            };
            return new ImportRow(line, value, null);
        } catch (EvidenceProblem invalid) {
            return new ImportRow(line, null, invalid.getMessage());
        } catch (IllegalArgumentException | DateTimeParseException invalid) {
            return new ImportRow(line, null, "Invalid number, date, UUID, promotion or tax status");
        }
    }

    private static BigDecimal decimal(String field) {
        return field.isBlank() ? null : new BigDecimal(field.strip());
    }

    private static LocalDate date(String field) {
        return field.isBlank() ? null : LocalDate.parse(field.strip());
    }

    private static boolean booleanValue(String value) {
        return switch (value) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("Invalid boolean");
        };
    }
}
