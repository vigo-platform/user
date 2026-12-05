package ir.vigoapp.user.service.storage;

import ir.vigoapp.contracts.storage.v1.FileMetadata;
import ir.vigoapp.contracts.storage.v1.FileStatus;
import ir.vigoapp.user.repository.PlanFileAssignmentRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.regex.Pattern;

/** Persists file identity facts from an authenticated Storage metadata response. */
@Component
@RequiredArgsConstructor
public class ProgramFileStorageEvidence {
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private final PlanFileAssignmentRepository assignments;

    public void record(UUID requestedId, long coachId, FileMetadata metadata) {
        if (requestedId.toString().equals(metadata.getFileId()) && metadata.getOwnerUserId() == coachId
                && metadata.getStatus() == FileStatus.FILE_STATUS_ACTIVE && metadata.getSizeBytes() > 0
                && SHA256.matcher(metadata.getChecksumSha256()).matches()) {
            assignments.recordStorageEvidence(requestedId, coachId, metadata.getSizeBytes(), metadata.getChecksumSha256());
        }
    }
}
