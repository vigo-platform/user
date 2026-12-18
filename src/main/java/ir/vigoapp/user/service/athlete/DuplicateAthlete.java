package ir.vigoapp.user.service.athlete;

import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.entity.athlete.CoachAthlete;

public final class DuplicateAthlete extends ApiException {
    public final long athleteId;

    DuplicateAthlete(CoachAthlete row) {
        super(409, row.getArchivedAt() == null ? "ALREADY_ADDED" : "ARCHIVED",
                "Athlete already on this roster", "شاگرد قبلاً در فهرست شما ثبت شده است");
        athleteId = row.getId();
    }
}
