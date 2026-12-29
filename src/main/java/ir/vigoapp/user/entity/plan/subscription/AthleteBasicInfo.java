package ir.vigoapp.user.entity.plan.subscription;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

/** Per-subscription measurements, independent of the assessment questionnaire. */
@Embeddable
public record AthleteBasicInfo(
        @NotNull @Min(1) @Max(120) @JsonDeserialize(using = WholeYears.class)
        @Column(name = "basic_age_years") Integer ageYears,
        @NotNull @DecimalMin("30") @DecimalMax("300") @Digits(integer = 3, fraction = 2)
        @Column(name = "basic_height_cm", precision = 5, scale = 2) BigDecimal heightCm,
        @NotNull @DecimalMin("1") @DecimalMax("700") @Digits(integer = 3, fraction = 2)
        @Column(name = "basic_weight_kg", precision = 5, scale = 2) BigDecimal weightKg) {

    /** Use numeric equality across JSON retries and database decimal scales. */
    public String canonical() {
        return ageYears + "|" + heightCm.stripTrailingZeros().toPlainString()
                + "|" + weightKg.stripTrailingZeros().toPlainString();
    }

    /** Do not let Jackson silently truncate a fractional age. */
    public static final class WholeYears extends ValueDeserializer<Integer> {
        @Override public Integer deserialize(JsonParser parser, DeserializationContext context) {
            if (!parser.hasToken(JsonToken.VALUE_NUMBER_INT)) {
                return context.reportInputMismatch(Integer.class, "ageYears must be an integer");
            }
            return parser.getIntValue();
        }
    }

    @Override public String toString() { return "AthleteBasicInfo[redacted]"; }
}
