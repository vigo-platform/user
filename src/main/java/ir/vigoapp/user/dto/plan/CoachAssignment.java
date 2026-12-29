package ir.vigoapp.user.dto.plan;

import jakarta.validation.constraints.*;
import jakarta.validation.Valid;
import ir.vigoapp.user.entity.plan.subscription.AthleteBasicInfo;
import java.time.Instant;
import java.util.UUID;

public final class CoachAssignment {
    private CoachAssignment() {}

    public record Create(@NotNull @Positive Long planId,
                         @NotNull Boolean assessmentRequired,
                         @NotNull UUID idempotencyKey,
                         Instant startsAt,
                         @Min(1) @Max(365) Integer durationDays,
                         @PositiveOrZero Long amount,
                         @Size(max = 2000) String description,
                         @Valid AthleteBasicInfo basicInfo) {}

    public record Edit(@PositiveOrZero Long amount, @Size(max = 2000) String description) {}
}
