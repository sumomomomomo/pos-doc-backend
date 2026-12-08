package horse.sumomo.pos_doc_backend.ingestion.application;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable input to the single database transaction that persists an
 * accepted upload.
 *
 * <p>Carries the validated request facts, the spooled file location, and the
 * identifiers (plus the PII-free object key and the already-serialized
 * outbox payload) generated before the MinIO upload. Nothing PII-sensitive
 * beyond the deliberately persisted display values (filename segment, eRef,
 * optional policy number, uploader subject) is carried here, and
 * {@link #toString()} exposes none of it.
 *
 * <p>The four trailing upload-protocol fields are {@code null}-tolerant, so the
 * original 16-argument form (no idempotency key, ordinary duplicate handling)
 * stays source-compatible: {@code idempotencyKey} and
 * {@code requestFingerprint} carry the validated client key and the canonical
 * payload fingerprint that are persisted atomically with the record; {@code
 * duplicateConfirmed} is {@code true} only when the client explicitly accepted
 * a normalized eRef/policy collision ({@code KEEP_BOTH}), which exempts the row
 * from the active-uniqueness indexes; and {@code duplicateOfPosRecordId} is the
 * deterministic existing record the retained copy refers to (a scalar link, not
 * a JPA association).
 *
 * <p>{@link #withExplicitDuplicate(UUID)} re-tags an already-uploaded command
 * for a retry after a late uniqueness conflict: identifiers, object key, and
 * spooled path are reused verbatim, so a retry never re-uploads or orphans an
 * archive.
 */
public record UploadCommand(String safeFilename, String displayEref, String displayPolicyNumber,
		String contentType, Path spooledPath, long compressedBytes, String sha256, int pdfCount,
		String uploaderSubject, Instant requestedAt, UUID storageObjectId, UUID posRecordId, UUID jobId,
		UUID outboxEventId, String objectKey, String payloadJson, String idempotencyKey,
		String requestFingerprint, boolean duplicateConfirmed, UUID duplicateOfPosRecordId) {

	/**
	 * Original form: no idempotency key, no fingerprint, no explicit duplicate.
	 */
	public UploadCommand(String safeFilename, String displayEref, String displayPolicyNumber,
			String contentType, Path spooledPath, long compressedBytes, String sha256, int pdfCount,
			String uploaderSubject, Instant requestedAt, UUID storageObjectId, UUID posRecordId, UUID jobId,
			UUID outboxEventId, String objectKey, String payloadJson) {
		this(safeFilename, displayEref, displayPolicyNumber, contentType, spooledPath, compressedBytes, sha256,
				pdfCount, uploaderSubject, requestedAt, storageObjectId, posRecordId, jobId, outboxEventId,
				objectKey, payloadJson, null, null, false, null);
	}

	public UploadCommand {
		Objects.requireNonNull(safeFilename, "safeFilename must not be null");
		Objects.requireNonNull(displayEref, "displayEref must not be null");
		Objects.requireNonNull(contentType, "contentType must not be null");
		Objects.requireNonNull(spooledPath, "spooledPath must not be null");
		Objects.requireNonNull(sha256, "sha256 must not be null");
		Objects.requireNonNull(uploaderSubject, "uploaderSubject must not be null");
		Objects.requireNonNull(requestedAt, "requestedAt must not be null");
		Objects.requireNonNull(storageObjectId, "storageObjectId must not be null");
		Objects.requireNonNull(posRecordId, "posRecordId must not be null");
		Objects.requireNonNull(jobId, "jobId must not be null");
		Objects.requireNonNull(outboxEventId, "outboxEventId must not be null");
		Objects.requireNonNull(objectKey, "objectKey must not be null");
		Objects.requireNonNull(payloadJson, "payloadJson must not be null");
		if (compressedBytes < 0) {
			throw new IllegalArgumentException("compressedBytes must be >= 0");
		}
		if (pdfCount < 0) {
			throw new IllegalArgumentException("pdfCount must be >= 0");
		}
		if (duplicateConfirmed && duplicateOfPosRecordId == null) {
			throw new IllegalArgumentException("duplicateOfPosRecordId must be set when duplicateConfirmed is true");
		}
		if (duplicateOfPosRecordId != null && duplicateOfPosRecordId.equals(posRecordId)) {
			throw new IllegalArgumentException("a record cannot be a duplicate of itself");
		}
		if (idempotencyKey != null && requestFingerprint == null) {
			throw new IllegalArgumentException("requestFingerprint must be set when an idempotency key is present");
		}
	}

	/**
	 * Returns an equivalent command that is explicitly marked as a retained
	 * duplicate of {@code existingPosRecordId}. All identifiers, the object key,
	 * and the spooled path are carried over unchanged.
	 */
	public UploadCommand withExplicitDuplicate(UUID existingPosRecordId) {
		return new UploadCommand(this.safeFilename, this.displayEref, this.displayPolicyNumber, this.contentType,
				this.spooledPath, this.compressedBytes, this.sha256, this.pdfCount, this.uploaderSubject,
				this.requestedAt, this.storageObjectId, this.posRecordId, this.jobId, this.outboxEventId,
				this.objectKey, this.payloadJson, this.idempotencyKey, this.requestFingerprint, true,
				java.util.Objects.requireNonNull(existingPosRecordId, "existingPosRecordId must not be null"));
	}

	@Override
	public String toString() {
		return "UploadCommand[posRecordId=" + this.posRecordId + ", jobId=" + this.jobId + "]";
	}

}
