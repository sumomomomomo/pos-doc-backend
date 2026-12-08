package horse.sumomo.pos_doc_backend.ingestion.application;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import horse.sumomo.pos_doc_backend.persistence.entity.PosRecordEntity;
import horse.sumomo.pos_doc_backend.persistence.entity.IngestionJobEntity;
import horse.sumomo.pos_doc_backend.persistence.repository.IngestionJobRepository;
import horse.sumomo.pos_doc_backend.persistence.repository.PosRecordRepository;

/**
 * Read-only lookups the intake orchestrator needs <em>outside</em> the write
 * transaction: the replay lookup for a previously accepted upload, and the
 * deterministic collision candidate for {@code KEEP_BOTH}.
 *
 * <p>Every method runs in its own {@link Propagation#REQUIRES_NEW} read-only
 * transaction. The orchestrator calls these after a failed {@code persist},
 * when the transaction it just left was rolled back and marked
 * rollback-only; a fresh transaction (with a fresh persistence context) is the
 * only way to read the committed winner without inheriting the poisoned
 * session. They are also used before any write starts, where they simply read
 * committed state.
 *
 * <p>These methods never write, never lock rows explicitly, and never decide
 * the outcome alone: the database unique indexes stay the final authority.
 */
@Service
public class UploadReplayLookup {

	private final PosRecordRepository posRecordRepository;
	private final IngestionJobRepository ingestionJobRepository;

	public UploadReplayLookup(PosRecordRepository posRecordRepository,
			IngestionJobRepository ingestionJobRepository) {
		this.posRecordRepository = posRecordRepository;
		this.ingestionJobRepository = ingestionJobRepository;
	}

	/**
	 * A previously accepted upload bound to an idempotency key.
	 *
	 * @param posRecordId the original record identifier
	 * @param jobId       the original queued job identifier
	 * @param fingerprint the fingerprint the key was bound to (may be
	 *            {@code null} for legacy rows, which never match)
	 */
	public record ReplayCandidate(UUID posRecordId, UUID jobId, String fingerprint) {
	}

	/**
	 * Finds the earlier accepted upload for this uploader and key, including
	 * soft-deleted records: a deleted record must still short-circuit a replay
	 * instead of creating a second archive and job.
	 *
	 * <p>Deliberately does not load the archive bytes, object key, filename,
	 * eRef, or policy number.
	 */
	@Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
	public Optional<ReplayCandidate> findReplayCandidate(String uploaderSubject, String idempotencyKey) {
		Optional<PosRecordEntity> record = this.posRecordRepository
				.findByUploadedByAndUploadIdempotencyKey(uploaderSubject, idempotencyKey);
		if (record.isEmpty()) {
			return Optional.empty();
		}
		UUID posRecordId = record.get().getId();
		List<IngestionJobEntity> jobs = this.ingestionJobRepository
				.findByPosRecordIdOrderByCreatedAtAsc(posRecordId);
		if (jobs.isEmpty()) {
			// Cannot happen for a committed intake (the four rows are atomic).
			throw new IntakeException(IntakeException.Code.INGESTION_JOB_NOT_FOUND);
		}
		return Optional.of(new ReplayCandidate(posRecordId, jobs.get(0).getId(),
				record.get().getUploadRequestFingerprint()));
	}

	/**
	 * Deterministically picks the active record an explicit duplicate refers
	 * to: the earliest (by upload instant, then identifier) of the normalized
	 * eRef match and the normalized policy match. The two matches may be
	 * different records; both stay visible and only one link is recorded.
	 *
	 * @return the existing record identifier, or {@code null} when neither
	 *         identifier collides
	 */
	@Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
	public UUID findDeterministicActiveDuplicate(String normalizedEref, String normalizedPolicy) {
		PosRecordEntity byEref = normalizedEref == null ? null
				: this.posRecordRepository.findByErefNumberNormalizedAndDeletedAtIsNull(normalizedEref).orElse(null);
		PosRecordEntity byPolicy = normalizedPolicy == null ? null
				: this.posRecordRepository.findByPolicyNumberNormalizedAndDeletedAtIsNull(normalizedPolicy)
						.orElse(null);
		if (byEref == null) {
			return byPolicy == null ? null : byPolicy.getId();
		}
		if (byPolicy == null || byPolicy.getId().equals(byEref.getId())) {
			return byEref.getId();
		}
		return earliest(byEref, byPolicy).getId();
	}

	/**
	 * Stable tie-break: oldest upload wins, then the smaller identifier.
	 */
	private static PosRecordEntity earliest(PosRecordEntity first, PosRecordEntity second) {
		Comparator<PosRecordEntity> byUpload = Comparator.comparing(PosRecordEntity::getUploadedAt)
				.thenComparing(record -> record.getId().toString());
		return byUpload.compare(first, second) <= 0 ? first : second;
	}

}
