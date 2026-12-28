package ec.uio.reports;

import ec.uio.reports.application.ReportRevisions.Revision;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;

/** Render validated, consented content only. No URLs, scripts, external documents or HTML. */
final class PrivatePdfRenderer {
    private PrivatePdfRenderer() {}

    static byte[] render(Revision revision) throws IOException {
        if (revision.review() == null || !revision.expected().equals(revision.review().approved())) {
            throw new IllegalStateException("EXACT_REVIEW_REQUIRED");
        }
        var report = revision.content();
        var lines = new ArrayList<String>();
        lines.add("UIO Market Intelligence | Informe privado");
        lines.add("Estudio " + report.study().id());
        lines.add("Informe " + report.reportId() + " | Versión " + report.version());
        lines.add("Revisión " + report.revisionId());
        lines.add("Corte " + report.study().cut().cutoff() + " | " + report.study().cut().snapshotId());
        lines.add("Aprobación " + revision.review().reviewedAt());
        lines.add("SHA-256 " + revision.digest());
        lines.add("Cobertura " + report.geographicCoverage());
        lines.add(report.geographicCaution());
        report.limitations().forEach(text -> lines.add("Limitación - " + text));
        for (var section : report.sections()) {
            lines.add("");
            lines.add(section.topic().name().replace('_', ' '));
            if (section.missing()) lines.add("Sin datos disponibles");
            for (var finding : section.findings()) {
                lines.add(finding.kind() + " - " + finding.text());
                var source = finding.source();
                lines.add("Fuente " + source.reference() + " (" + source.version() + "), "
                        + source.observedOn() + " - " + source.rights());
                if (finding.sample() != null) {
                    lines.add("Muestra n=" + finding.sample().size() + " - " + finding.sample().limitations());
                }
            }
            report.humanEdits().stream().filter(note -> note.topic() == section.topic())
                    .forEach(note -> lines.add("Nota del propietario - " + note.text()));
        }
        try (var document = new PDDocument(); var output = new ByteArrayOutputStream()) {
            document.setDocumentId(report.revisionId().getLeastSignificantBits());
            var font = new PDType1Font(Standard14Fonts.FontName.COURIER);
            var rows = new ArrayList<String>();
            for (String line : lines) wrap(rows, line);
            for (int offset = 0; offset < rows.size(); offset += 49) {
                var page = new PDPage(PDRectangle.A4);
                document.addPage(page);
                try (var stream = new PDPageContentStream(document, page)) {
                    stream.beginText();
                    stream.setFont(font, 10);
                    stream.setLeading(15);
                    stream.newLineAtOffset(42, 796);
                    for (String row : rows.subList(offset, Math.min(offset + 49, rows.size()))) {
                        stream.showText(row);
                        stream.newLine();
                    }
                    stream.endText();
                }
            }
            document.save(output);
            return output.toByteArray();
        }
    }

    private static void wrap(List<String> lines, String value) {
        for (String line : value.replace('\t', ' ').split("\\R", -1)) {
            for (int i = 0; i < Math.max(1, line.length()); i += 84) {
                if (lines.size() >= 4900) throw new IllegalArgumentException("PDF_SIZE_LIMIT");
                lines.add(line.substring(i, Math.min(i + 84, line.length())));
            }
        }
    }
}
