package horse.sumomo.pos_doc_backend.persistence;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import horse.sumomo.pos_doc_backend.persistence.entity.PosRecordEntity;
import horse.sumomo.pos_doc_backend.persistence.entity.StorageObjectEntity;
import horse.sumomo.pos_doc_backend.persistence.model.PosRecordStatus;
import horse.sumomo.pos_doc_backend.persistence.repository.PosRecordRepository;
import horse.sumomo.pos_doc_backend.persistence.repository.StorageObjectRepository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Focused persistence integration tests for explicit retained duplicates and
 * upload idempotency introduced by {@code V5__upload_replay_and_duplicates.sql}:
 * active-uniqueness now excludes confirmed duplicates, the single active lookup
 * stays deterministic when an original and its confirmed copy are both active,
 * and the idempotency key is unique per uploader across soft-deleted rows. Real
 * Spring context, real JPA, real SQLite, unique temporary database. Constraints
 * are proven by flushing, so only the database can satisfy the assertion.
 */
@SpringBootTest
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PosRecordDuplicateAndIdempotencyIntegrationTest {

	private static final String TEST_SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

	private static final Instant T0 = Instant.ofEpochMilli(1_700_000_000_000L);
	private static final Instant T_LATER = Instant.ofEpochMilli(1_700_000_500_000L);

	@Autowired
	private PosRecordRepository posRecordRepository;

	@Autowired
	private StorageObjectRepository storageObjectRepository;

	@DynamicPropertySource
	static void sqliteUrl(DynamicPropertyRegistry registry) throws Exception {
		Path dbFile = Files.createTempFile("pos-doc-dup-idem-test", ".db");
		dbFile.toFile().deleteOnExit();
		Path.of(dbFile.toString() + "-wal").toFile().deleteOnExit();
		Path.of(dbFile.toString() + "-shm").toFile().deleteOnExit();
		registry.add("SQLITE_URL", () -> "jdbc:sqlite:" + dbFile);
	}

	@Test
	void ordinaryErefDuplicateStillRejectedWhenNotConfirmed() {
		saveRecord("dup-uq-eref/original", "EREF-DUP-UQ", null, T0, "tester-subject");

		PosRecordEntity copy = newRecord("dup-uq-eref/copy", T0, "tester-subject");
		copy.setErefNumber("eref dup uq"); // same normalized value, not confirmed
		assertSqliteConstraintViolation(() -> this.posRecordRepository.saveAndFlush(copy),
				"UNIQUE constraint failed: pos_record.eref_number_normalized");
	}

	@Test
	void ordinaryPolicyDuplicateStillRejectedWhenNotConfirmed() {
		saveRecord("dup-uq-policy/original", null, "POLICY-DUP-UQ", T0, "tester-subject");

		PosRecordEntity copy = newRecord("dup-uq-policy/copy", T0, "tester-subject");
		copy.setPolicyNumber("policy dup uq"); // same normalized value, not confirmed
		assertSqliteConstraintViolation(() -> this.posRecordRepository.saveAndFlush(copy),
				"UNIQUE constraint failed: pos_record.policy_number_normalized");
	}

	@Test
	void confirmedErefCopySharesIdentifierWithActiveOriginal() {
		PosRecordEntity original = saveRecord("dup-ok-eref/original", "EREF-DUP-OK", null, T0, "tester-subject");

		PosRecordEntity copy = newRecord("dup-ok-eref/copy", T_LATER, "tester-subject");
		copy.setErefNumber("eref dup ok"); // same normalized value
		copy.setDuplicateConfirmed(true);
		copy.setDuplicateOfPosRecordId(original.getId());
		this.posRecordRepository.saveAndFlush(copy); // must not throw

		assertTrue(copy.isDuplicateConfirmed());
		assertEquals(original.getId(), copy.getDuplicateOfPosRecordId());
	}

	@Test
	void confirmedPolicyCopySharesIdentifierWithActiveOriginal() {
		PosRecordEntity original = saveRecord("dup-ok-policy/original", null, "POLICY-DUP-OK", T0, "tester-subject");

		PosRecordEntity copy = newRecord("dup-ok-policy/copy", T_LATER, "tester-subject");
		copy.setPolicyNumber("policy dup ok"); // same normalized value
		copy.setDuplicateConfirmed(true);
		copy.setDuplicateOfPosRecordId(original.getId());
		this.posRecordRepository.saveAndFlush(copy); // must not throw

		assertEquals(original.getId(), copy.getDuplicateOfPosRecordId());
	}

	@Test
	void singleLookupIsDeterministicWhenConfirmedDuplicateExists() {
		PosRecordEntity original = saveRecord("dup-lookup/original", "EREF-DUP-LOOKUP", null, T0, "tester-subject");

		PosRecordEntity copy = newRecord("dup-lookup/copy", T_LATER, "tester-subject");
		copy.setErefNumber("eref dup lookup"); // same normalized value, uploaded later than the original
		copy.setDuplicateConfirmed(true);
		copy.setDuplicateOfPosRecordId(original.getId());
		this.posRecordRepository.saveAndFlush(copy);

		// Both are active and share the normalized eRef; the deterministic
		// wrapper must return the earliest instead of throwing NonUniqueResult.
		Optional<PosRecordEntity> found = this.posRecordRepository
				.findByErefNumberNormalizedAndDeletedAtIsNull("EREFDUPLOOKUP");
		assertTrue(found.isPresent());
		assertEquals(original.getId(), found.get().getId());

		// existsBy keeps seeing every active record, confirmed copies included.
		assertTrue(this.posRecordRepository.existsByErefNumberNormalizedAndDeletedAtIsNull("EREFDUPLOOKUP"));
	}

	@Test
	void retainedCopyIsFoundAfterOriginalIsSoftDeleted() {
		PosRecordEntity original = saveRecord("dup-retain/original", "EREF-DUP-RETAIN", null, T0, "tester-subject");

		PosRecordEntity copy = newRecord("dup-retain/copy", T_LATER, "tester-subject");
		copy.setErefNumber("eref dup retain");
		copy.setDuplicateConfirmed(true);
		copy.setDuplicateOfPosRecordId(original.getId());
		this.posRecordRepository.saveAndFlush(copy);

		original.markDeleted(T_LATER);
		this.posRecordRepository.saveAndFlush(original);

		Optional<PosRecordEntity> active = this.posRecordRepository
				.findByErefNumberNormalizedAndDeletedAtIsNull("EREFDUPRETAIN");
		assertTrue(active.isPresent());
		assertEquals(copy.getId(), active.get().getId(), "the retained copy is now the only active match");
	}

	@Test
	void idempotencyKeyIsUniquePerUploaderAcrossSoftDelete() {
		PosRecordEntity first = newRecord("idem/uploader-a-1", T0, "tester-subject");
		first.setErefNumber("EREF-IDEM-A1");
		first.setUploadIdempotencyKey("key-shared");
		this.posRecordRepository.saveAndFlush(first);

		// A different uploader may reuse the same key.
		PosRecordEntity otherUploader = newRecord("idem/uploader-b-1", T0, "other-subject");
		otherUploader.setErefNumber("EREF-IDEM-B1");
		otherUploader.setUploadIdempotencyKey("key-shared");
		this.posRecordRepository.saveAndFlush(otherUploader);

		// Same uploader, same key: rejected while the first is active.
		PosRecordEntity clash = newRecord("idem/uploader-a-2", T0, "tester-subject");
		clash.setErefNumber("EREF-IDEM-A2");
		clash.setUploadIdempotencyKey("key-shared");
		assertSqliteConstraintViolation(() -> this.posRecordRepository.saveAndFlush(clash),
				"upload_idempotency_key");

		// Soft-deleting the first does not free the key for the same uploader:
		// a replay must not recreate a deleted upload.
		first.markDeleted(T_LATER);
		this.posRecordRepository.saveAndFlush(first);

		PosRecordEntity afterDelete = newRecord("idem/uploader-a-3", T0, "tester-subject");
		afterDelete.setErefNumber("EREF-IDEM-A3");
		afterDelete.setUploadIdempotencyKey("key-shared");
		assertSqliteConstraintViolation(() -> this.posRecordRepository.saveAndFlush(afterDelete),
				"upload_idempotency_key");

		// Replay lookup finds the deleted record (deleted rows are included).
		Optional<PosRecordEntity> replay = this.posRecordRepository
				.findByUploadedByAndUploadIdempotencyKey("tester-subject", "key-shared");
		assertTrue(replay.isPresent());
		assertEquals(first.getId(), replay.get().getId());
		assertNotNull(replay.get().getDeletedAt());
	}

	private PosRecordEntity newRecord(String objectKey, Instant uploadedAt, String uploadedBy) {
		StorageObjectEntity archive = new StorageObjectEntity(
				UUID.randomUUID(), objectKey, "archive.zip", "application/zip", 128L, TEST_SHA, T0);
		this.storageObjectRepository.saveAndFlush(archive);
		return new PosRecordEntity(UUID.randomUUID(), archive, PosRecordStatus.UPLOADED,
				uploadedBy, uploadedAt, uploadedAt);
	}

	private PosRecordEntity saveRecord(String objectKey, String eref, String policy, Instant uploadedAt,
			String uploadedBy) {
		PosRecordEntity record = newRecord(objectKey, uploadedAt, uploadedBy);
		record.setErefNumber(eref);
		record.setPolicyNumber(policy);
		return this.posRecordRepository.saveAndFlush(record);
	}

	private static void assertSqliteConstraintViolation(Runnable action, String expectedConstraintMessage) {
		DataAccessException failure = assertThrows(DataAccessException.class, action::run);
		StringBuilder chain = new StringBuilder();
		for (Throwable t = failure; t != null; t = t.getCause()) {
			chain.append(t.getClass().getName()).append(": ").append(t.getMessage()).append("\n");
			if (t.getCause() == t) {
				break;
			}
		}
		assertTrue(chain.toString().contains(expectedConstraintMessage),
				"expected a SQLite constraint violation containing <" + expectedConstraintMessage
						+ "> but the failure chain was: " + chain);
	}

}
