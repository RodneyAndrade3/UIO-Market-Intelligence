package ec.uio.analysis.domain;

import ec.uio.analysis.domain.GapAssessment.State;
import ec.uio.analysis.domain.StudyCut.Topic;
import java.util.List;
import java.util.Optional;

/** A local MS-07 draft template. No observation, source text or personal data is sent to a model. */
public record SurveySuggestion(String title, List<Question> questions, RecruitmentPlan recruitment) {
    public record RecruitmentPlan(String audience, String method, Integer responseTarget, String samplingRationale) {}
    public record Question(String prompt, String purpose, String rationale, String type,
                           List<String> options, boolean mandatory) {}

    public static Optional<SurveySuggestion> from(GapAssessment plan) {
        if (plan.superseded() || !"cafeteria".equals(plan.cut().context().activity())) return Optional.empty();
        return plan.recommendations().stream().filter(item -> item.gap().topic() == Topic.CUSTOMERS
                && (item.state() == State.ACCEPTED || item.state() == State.IN_PROGRESS))
                .findFirst().map(ignored -> new SurveySuggestion("Hábitos de consumo en cafeterías", List.of(
                        new Question("En los últimos siete días, ¿cuántas veces compraste en una cafetería de la zona?",
                                "Conocer la frecuencia de compra.", "Incluir también a quienes no compraron.",
                                "SINGLE_CHOICE", List.of("Ninguna", "Una", "Dos o tres", "Cuatro o más",
                                "No recuerdo"), false),
                        new Question("¿Qué factores influyen en tu decisión de comprar o no en una cafetería de la zona?",
                                "Identificar preferencias y barreras.", "Evitar sugerir motivos de compra.",
                                "TEXT", List.of(), false)),
                        new RecruitmentPlan("Personas adultas que visitan la zona del estudio",
                                "Invitar a participar de forma voluntaria en distintos días y horarios.", null,
                                "Muestra de conveniencia. Los resultados no representan a toda la población.")));
    }
}
