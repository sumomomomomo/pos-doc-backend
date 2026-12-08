package horse.sumomo.pos_doc_backend.persistence.repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import horse.sumomo.pos_doc_backend.persistence.entity.PosRecordEntity;

/**
 * Repository for POS records.
 *
 * <p>Application code must use the active-record variants (filtering on
 * {@code deletedAt IS NULL}) for normal reads. The inherited
 * {@code findById} remains available for internal persistence tests and
 * future administrative use.
 *
 * <p>{@link JpaSpecificationExecutor} supports the dynamic active-record search
 * filter; the search service always adds a {@code deletedAt IS NULL} predicate.
 */
public interface PosRecordRepository extends JpaRepository<PosRecordEntity, UUID>,
		JpaSpecificationExecutor<PosRecordEntity> {

	Optional<PosRecordEntity> findByIdAndDeletedAtIsNull(UUID id);

	@Query("SELECT r FROM PosRecordEntity r JOIN FETCH r.sourceArchive "
			+ "WHERE r.id = :posRecordId AND r.deletedAt IS NULL")
	Optional<PosRecordEntity> findActiveRecordWithSourceArchive(@Param("posRecordId") UUID posRecordId);

	/**
	 * Deterministically picks the earliest active record for a normalized eRef
	 * (by upload instant, then identifier). An explicitly confirmed retained
	 * duplicate shares the same normalized eRef while remaining active, so a
	 * plain single-result lookup could otherwise throw; ordering keeps this
	 * stable. Callers should use this rather than the legacy single-result name.
	 */
	Optional<PosRecordEntity> findFirstByErefNumberNormalizedAndDeletedAtIsNullOrderByUploadedAtAscIdAsc(
			String normalized);

	/**
	 * Deterministic policy-number counterpart of
	 * {@link #findFirstByErefNumberNormalizedAndDeletedAtIsNullOrderByUploadedAtAscIdAsc(String)}.
	 */
	Optional<PosRecordEntity> findFirstByPolicyNumberNormalizedAndDeletedAtIsNullOrderByUploadedAtAscIdAsc(
			String normalized);

	/**
	 * Legacy single-result name, retained as a deterministic wrapper so existing
	 * callers and tests keep compiling and never see a spurious
	 * NonUniqueResultException once duplicates exist.
	 */
	default Optional<PosRecordEntity> findByErefNumberNormalizedAndDeletedAtIsNull(String normalized) {
		return findFirstByErefNumberNormalizedAndDeletedAtIsNullOrderByUploadedAtAscIdAsc(normalized);
	}

	/**
	 * Legacy single-result name, retained as a deterministic wrapper (see the
	 * eRef counterpart).
	 */
	default Optional<PosRecordEntity> findByPolicyNumberNormalizedAndDeletedAtIsNull(String normalized) {
		return findFirstByPolicyNumberNormalizedAndDeletedAtIsNullOrderByUploadedAtAscIdAsc(normalized);
	}

	/**
	 * Finds a prior upload for this uploader and idempotency key, including
	 * soft-deleted records: a deleted record must still short-circuit a replay
	 * instead of recreating the upload. The (uploaded_by, upload_idempotency_key)
	 * unique index guarantees at most one match.
	 */
	Optional<PosRecordEntity> findByUploadedByAndUploadIdempotencyKey(String uploadedBy,
			String uploadIdempotencyKey);

	boolean existsByErefNumberNormalizedAndDeletedAtIsNull(String normalized);

	boolean existsByPolicyNumberNormalizedAndDeletedAtIsNull(String normalized);

	/**
	 * Raw (un-normalized) consultant names of all active (not soft-deleted)
	 * records, one element per record, used to compute folder statistics.
	 *
	 * <p>Elements are {@code null} for records with no consultant name; they are
	 * deliberately <em>not</em> filtered by status, so retained duplicates and
	 * OCR-pending records are included. The scalar projection avoids loading
	 * full entities for what is a counting query.
	 */
	@Query("SELECT r.consultantName FROM PosRecordEntity r WHERE r.deletedAt IS NULL")
	List<String> findActiveConsultantNames();

}
