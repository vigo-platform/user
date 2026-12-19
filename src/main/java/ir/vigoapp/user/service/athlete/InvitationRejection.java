package ir.vigoapp.user.service.athlete;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;

/** A public gRPC status plus an internal, fixed diagnostic reason (not sent to clients). */
public final class InvitationRejection extends StatusRuntimeException {
    private final String reason;
    private final long invitationId;

    InvitationRejection(Status status, String reason, long invitationId) {
        super(status);
        this.reason = reason;
        this.invitationId = invitationId;
    }

    public String reason() { return reason; }
    public long invitationId() { return invitationId; }
}
