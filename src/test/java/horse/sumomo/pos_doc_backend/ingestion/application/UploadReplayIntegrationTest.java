package horse.sumomo.pos_doc_backend.ingestion.application;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.yourcompany.pos.api.model.DuplicateAction;

import horse.sumomo.pos_doc_backend.infrastructure.minio.MinioObjectStorage;
import horse.sumomo.pos_doc_backend.security.SecurityPrincipal;

import io.minio.ListObjectsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import org.testcontainers.containers.MinIOContainer;
import org.testcontainers.utility.DockerImageName;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Upload-protocol integration tests for {@link PosArchiveIntakeService}
 * (WRO-001): idempotent replay, key scoping and races, and the
 * {@code REJECT}/{@code KEEP_BOTH} duplicate outcomes.
 *
 * <p>Runs against a real, isolated Testcontainers MinIO and a real temporary
 * SQLite database, so the unique indexes (not a mock) decide the races. The
 * outbox relay and RabbitMQ consumer stay disabled: only the intake side and
 * its outbox rows are asserted. The service is called directly (not through
 * MockMvc), so these tests pin the intake contract independently of the
 * controller wiring.
 *
 * <p>Nothing here asserts on log output; idempotency keys and fingerprints are
 * protocol data and are never compared against logs.
 */
@SpringBootTest(properties = {
		"app.messaging.outbox.enabled=false",
		"app.ingestion.consumer.enabled=false"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class UploadReplayIntegrationTest {

	private static final String TEST_BUCKET = "pos-documents-replay-test";
	private static final DockerImageName MINIO_IMAGE = DockerImageName
			.parse("cgr.dev/chainguard/minio:latest")
			.asCompatibleSubstituteFor("minio/minio");

	private static final String USER_A = "stack-test:replay-user-a";
	private static final String USER_B = "stack-test:replay-user-b";

	private static MinIOContainer minio;
	private static MinioClient adminClient;

	@Autowired
	private PosArchiveIntakeService intakeService;

	@Autowired
	private MinioObjectStorage storage;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@DynamicPropertySource
	static void containerProperties(DynamicPropertyRegistry registry) throws Exception {
		minio = new MinIOContainer(MINIO_IMAGE)
				.withUserName("replay-access-key")
				.withPassword("replay-secret-key-change-me");
		minio.start();

		adminClient = MinioClient.builder()
				.endpoint(minio.getS3URL())
				.credentials(minio.getUserName(), minio.getPassword())
				.build();
		adminClient.makeBucket(MakeBucketArgs.builder().bucket(TEST_BUCKET).build());

		registry.add("storage.minio.endpoint", minio::getS3URL);
		registry.add("storage.minio.access-key", minio::getUserName);
		registry.add("storage.minio.secret-key", minio::getPassword);
		registry.add("storage.minio.bucket", () -> TEST_BUCKET);

		Path sqliteDbFile = Files.createTempFile("pos-doc-replay-test", ".db");
		sqliteDbFile.toFile().deleteOnExit();
		Path.of(sqliteDbFile.toString() + "-wal").toFile().deleteOnExit();
		Path.of(sqliteDbFile.toString() + "-shm").toFile().deleteOnExit();
		registry.add("SQLITE_URL", () -> "jdbc:sqlite:" + sqliteDbFile);
	}

	@AfterAll
	static void stopContainer() throws Exception {
		if (minio != null && minio.isRunning()) {
			minio.stop();
		}
		if (adminClient != null) {
			adminClient.close();
		}
	}

	@BeforeEach
	void authenticateDefaultUploader() throws Exception {
		// This class owns its temporary database and bucket. Each test commits
		// independently, including requests on worker threads.
		for (String table : List.of("outbox_event", "ingestion_job", "pos_record", "storage_object")) {
			this.jdbcTemplate.update("DELETE FROM " + table);
		}
		for (String key : objectKeySet()) {
			this.storage.delete(key);
		}
		authenticate(USER_A);
	}

	@AfterEach
	void clearUploader() {
		SecurityContextHolder.clearContext();
	}

	// ------------------------------------------------------------------
	// plain (legacy) upload path stays unchanged
	// ------------------------------------------------------------------

	@Test
	void legacyTwoArgAndExplicitNullProtocolUploadsStoreNoProtocolColumns() {
		UploadResult legacy = upload("EREF-2026-9001.zip", archive("legacy-a"), null, null, null);
		UploadResult explicit = assertDoesNotThrow(() -> this.intakeService.intake(
				file("EREF-2026-9002.zip", archive("legacy-b")), null, null, null));
		assertNotNull(legacy.posRecordId());
		assertNotNull(explicit.posRecordId());

		assertEquals(2, recordCount());
		assertEquals(0, this.jdbcTemplate.queryForObject(
				"SELECT count(*) FROM pos_record WHERE upload_idempotency_key IS NOT NULL "
						+ "OR upload_request_fingerprint IS NOT NULL", Integer.class).intValue(),
				"legacy uploads must not write protocol columns");
		assertFalse(duplicateConfirmed(legacy.posRecordId().toString()),
				"a collision-free upload must stay unconfirmed");
		assertFalse(duplicateConfirmed(explicit.posRecordId().toString()));
		assertNull(duplicateOf(legacy.posRecordId().toString()));
		assertNull(duplicateOf(explicit.posRecordId().toString()));
	}

	// ------------------------------------------------------------------
	// replay
	// ------------------------------------------------------------------

	@Test
	void sameKeyAndSamePayloadReplaysOriginalIdentifiersAndStoresProtocolColumnsOnce() throws Exception {
		byte[] zip = archive("replay-identical");
		String key = "key-identical-1";
		UploadResult first = upload("EREF-2026-9010.zip", zip, "POL-9010", key, DuplicateAction.REJECT);

		int records = recordCount();
		int jobs = rowCount("ingestion_job");
		int outbox = rowCount("outbox_event");
		Set<String> objects = objectKeySet();

		UploadResult second = upload("EREF-2026-9010.zip", zip, "POL-9010", key, DuplicateAction.REJECT);
		UploadResult third = upload("EREF-2026-9010.zip", zip, "POL-9010", key, null);

		assertEquals(first.posRecordId(), second.posRecordId());
		assertEquals(first.jobId(), second.jobId());
		assertEquals(first.posRecordId(), third.posRecordId());
		assertEquals(first.jobId(), third.jobId());

		assertEquals(records, recordCount(), "a replay must not create a record");
		assertEquals(jobs, rowCount("ingestion_job"), "a replay must not create a job");
		assertEquals(outbox, rowCount("outbox_event"), "a replay must not create an outbox event");
		assertEquals(objects, objectKeySet(), "a replay must not store the archive again");

		assertEquals(1, keyRowCount(key));
		assertEquals(64, storedFingerprint(first).length(), "the fingerprint is a SHA-256 hex digest");
		assertTrue(storedFingerprint(first).matches("[0-9a-f]{64}"));
	}

	@Test
	void replayAfterSoftDeleteStillReturnsTheOriginalIdentifiers() {
		byte[] zip = archive("replay-deleted");
		String key = "key-deleted-1";
		UploadResult first = upload("EREF-2026-9020.zip", zip, null, key, null);
		softDelete(first.posRecordId().toString());

		int records = recordCount();
		UploadResult replay = upload("EREF-2026-9020.zip", zip, null, key, null);

		assertEquals(first.posRecordId(), replay.posRecordId());
		assertEquals(first.jobId(), replay.jobId());
		assertEquals(records, recordCount(), "a deleted record must not free the key for a new upload");
	}

	@Test
	void deletedRecordKeepsItsKeyOccupiedForDifferentPayloads() {
		UploadResult first = upload("EREF-2026-9030.zip", archive("deleted-key"), null, "key-deleted-2", null);
		softDelete(first.posRecordId().toString());

		IntakeException error = assertThrows(IntakeException.class,
				() -> upload("EREF-2026-9030.zip", archive("different-bytes"), null, "key-deleted-2", null));
		assertEquals(IntakeException.Code.IDEMPOTENCY_KEY_REUSED, error.getCode());
	}

	@Test
	void sameKeyWithDifferentArchiveBytesIsAStableConflict() throws Exception {
		UploadResult first = upload("EREF-2026-9040.zip", archive("payload-v1"), null, "key-bytes-1", null);
		Set<String> objects = objectKeySet();
		int records = recordCount();

		IntakeException error = assertThrows(IntakeException.class,
				() -> upload("EREF-2026-9040.zip", archive("payload-v2"), null, "key-bytes-1", null));

		assertEquals(IntakeException.Code.IDEMPOTENCY_KEY_REUSED, error.getCode());
		assertEquals(409, error.getCode().httpStatus());
		assertEquals(records, recordCount());
		assertEquals(objects, objectKeySet(), "a mismatching replay must not store an archive");
		assertArrayEquals(archive("payload-v1"), readAll(this.storage.get(objectKeyOf(first))),
				"the original archive must remain byte-identical");
	}

	@Test
	void sameKeyWithDifferentFilenameIsAConflictBeforeAnyDuplicateCheck() {
		byte[] zip = archive("payload-filename");
		upload("EREF-2026-9050.zip", zip, null, "key-filename-1", null);
		int records = recordCount();

		IntakeException error = assertThrows(IntakeException.class,
				() -> upload("EREF-2026-9051.zip", zip, null, "key-filename-1", null));

		assertEquals(IntakeException.Code.IDEMPOTENCY_KEY_REUSED, error.getCode());
		assertEquals(records, recordCount());
	}

	@Test
	void sameKeyWithDifferentPolicyIsAConflictNotADuplicateUpload() {
		byte[] zip = archive("payload-policy");
		upload("EREF-2026-9060.zip", zip, null, "key-policy-1", null);
		int records = recordCount();

		IntakeException error = assertThrows(IntakeException.class,
				() -> upload("EREF-2026-9060.zip", zip, "POL-9060", "key-policy-1", null));

		assertEquals(IntakeException.Code.IDEMPOTENCY_KEY_REUSED, error.getCode());
		assertEquals(records, recordCount());
	}

	@Test
	void sameKeyWithDifferentPolicyDisplayIsAConflict() {
		byte[] zip = archive("policy-display");
		String key = "policy-display-key";
		upload("EREF-DISPLAY.zip", zip, "POL-123", key, null);
		IntakeException conflict = assertThrows(IntakeException.class,
				() -> upload("EREF-DISPLAY.zip", zip, "pol123", key, null));
		assertEquals(IntakeException.Code.IDEMPOTENCY_KEY_REUSED, conflict.getCode());
		assertEquals(1, recordCount());
	}

	@Test
	void sameKeyWithDifferentDuplicateActionIsAConflict() {
		byte[] zip = archive("payload-action");
		upload("EREF-2026-9070.zip", zip, null, "key-action-1", DuplicateAction.REJECT);
		int records = recordCount();

		IntakeException error = assertThrows(IntakeException.class,
				() -> upload("EREF-2026-9070.zip", zip, null, "key-action-1", DuplicateAction.KEEP_BOTH));

		assertEquals(IntakeException.Code.IDEMPOTENCY_KEY_REUSED, error.getCode());
		assertEquals(records, recordCount(), "a mismatching action must not create a retained copy");
	}

	@Test
	void malformedIdempotencyKeysFailClosedBeforeAnyWork() throws Exception {
		Set<String> objects = objectKeySet();
		int records = recordCount();
		List<String> rejected = List.of("", "   ", " leading-space", "trailing-space ", "with space",
				"tab\tinside", "newline\ninside", "\u00e9accent", "n".repeat(201));

		for (String key : rejected) {
			IntakeException error = assertThrows(IntakeException.class,
					() -> upload("EREF-2026-9080.zip", archive("bad-key"), null, key, null),
					"key must be rejected: " + key.length() + " chars");
			assertEquals(IntakeException.Code.INVALID_IDEMPOTENCY_KEY, error.getCode());
			assertEquals(400, error.getCode().httpStatus());
		}
		assertEquals(200, IdempotencyKeys.normalize("n".repeat(200)).length(),
				"exactly 200 printable characters must be accepted by the validator");

		assertEquals(records, recordCount());
		assertEquals(objects, objectKeySet());
	}

	// ------------------------------------------------------------------
	// key scoping and races
	// ------------------------------------------------------------------

	@Test
	void twoUploadersMayUseTheSameKeyIndependently() throws Exception {
		byte[] zip = archive("shared-key");
		String key = "key-shared-1";
		int jobsBefore = rowCount("ingestion_job");
		int outboxBefore = rowCount("outbox_event");
		Set<String> objectsBefore = objectKeySet();

		UploadResult uploaderAResult = upload("EREF-2026-9090.zip", zip, null, key, null);
		authenticate(USER_B);
		UploadResult uploaderBResult = upload("EREF-2026-9091.zip", zip, null, key, null);
		assertEquals(uploaderBResult, upload("EREF-2026-9091.zip", zip, null, key, null));
		authenticate(USER_A);
		assertEquals(uploaderAResult, upload("EREF-2026-9090.zip", zip, null, key, null));

		assertNotEquals(uploaderAResult.posRecordId(), uploaderBResult.posRecordId());
		assertNotEquals(uploaderAResult.jobId(), uploaderBResult.jobId());
		assertEquals(2, keyRowCount(key), "the key is scoped per uploader, so both rows keep it");
		assertEquals(2, recordCount());
		assertEquals(jobsBefore + 2, rowCount("ingestion_job"));
		assertEquals(outboxBefore + 2, rowCount("outbox_event"));

		Set<String> created = new java.util.HashSet<>(objectKeySet());
		created.removeAll(objectsBefore);
		assertEquals(2, created.size(), "each uploader gets their own archive object");
		assertEquals(2, distinctRecordPrefixes(created).size(),
				"each archive lives under its own record prefix");
	}

	private static Set<String> distinctRecordPrefixes(Set<String> objectKeys) {
		Set<String> prefixes = new java.util.HashSet<>();
		for (String objectKey : objectKeys) {
			prefixes.add(objectKey.substring(0, objectKey.lastIndexOf('/')));
		}
		return prefixes;
	}

	@Test
	void concurrentSameKeyUploadsCommitExactlyOneRecordAndOneArchive() throws Exception {
		byte[] zip = archive("race");
		String key = "key-race-1";
		Set<String> objectsBefore = objectKeySet();
		int recordsBefore = recordCount();
		int jobsBefore = rowCount("ingestion_job");
		int outboxBefore = rowCount("outbox_event");

		ExecutorService pool = Executors.newFixedThreadPool(2);
		CountDownLatch start = new CountDownLatch(1);
		Callable<Object> attempt = () -> {
			authenticate(USER_A);
			start.await(30, TimeUnit.SECONDS);
			try {
				return upload("EREF-2026-9100.zip", zip, null, key, null);
			}
			catch (RuntimeException e) {
				return e;
			}
		};
		try {
			List<Future<Object>> futures = List.of(pool.submit(attempt), pool.submit(attempt));
			start.countDown();
			List<Object> outcomes = new ArrayList<>();
			for (Future<Object> future : futures) {
				outcomes.add(future.get(60, TimeUnit.SECONDS));
			}

			List<UploadResult> accepted = outcomes.stream()
					.filter(UploadResult.class::isInstance)
					.map(UploadResult.class::cast)
					.toList();
			assertEquals(2, accepted.size(), "both retries must return the accepted result, got " + outcomes);
			for (UploadResult result : accepted) {
				assertEquals(accepted.get(0).posRecordId(), result.posRecordId(),
						"every accepted response must carry the winner's record id");
				assertEquals(accepted.get(0).jobId(), result.jobId(),
						"every accepted response must carry the winner's job id");
			}
			assertEquals(1, keyRowCount(key), "exactly one record may hold (uploader, key)");
			assertEquals(recordsBefore + 1, recordCount());
			assertEquals(jobsBefore + 1, rowCount("ingestion_job"),
					"exactly one job may be committed for the key");
			assertEquals(outboxBefore + 1, rowCount("outbox_event"),
					"exactly one outbox event may be committed for the key");
			Set<String> created = new java.util.HashSet<>(objectKeySet());
			created.removeAll(objectsBefore);
			assertEquals(1, created.size(), "the losing request must compensate its own archive");
			assertArrayEquals(zip, readAll(this.storage.get(created.iterator().next())));
		}
		finally {
			pool.shutdownNow();
		}
	}

	// ------------------------------------------------------------------
	// duplicate handling
	// ------------------------------------------------------------------

	@Test
	void ordinaryErefCollisionIsRejectedAndCompensatesTheNewArchive() throws Exception {
		byte[] firstBytes = archive("reject-eref-1");
		UploadResult original = upload("EREF-2026-9200.zip", firstBytes, null, null, null);
		Set<String> objects = objectKeySet();
		int records = recordCount();

		IntakeException error = assertThrows(IntakeException.class, () -> upload("EREF-2026-9200.zip",
				archive("reject-eref-2"), null, null, DuplicateAction.REJECT));

		assertEquals(IntakeException.Code.DUPLICATE_EREF_NUMBER, error.getCode());
		assertEquals(records, recordCount());
		assertEquals(objects, objectKeySet(), "the rejected archive must be compensated");
		assertArrayEquals(firstBytes, readAll(this.storage.get(objectKeyOf(original))),
				"the original archive must remain byte-identical");
	}

	@Test
	void ordinaryPolicyCollisionIsRejected() {
		upload("EREF-2026-9210.zip", archive("reject-policy-1"), "POL-9210", null, null);
		int records = recordCount();

		IntakeException error = assertThrows(IntakeException.class, () -> upload("EREF-2026-9211.zip",
				archive("reject-policy-2"), "POL-9210", null, DuplicateAction.REJECT));

		assertEquals(IntakeException.Code.DUPLICATE_POLICY_NUMBER, error.getCode());
		assertEquals(records, recordCount());
	}

	@Test
	void keepBothWithoutCollisionStoresAnOrdinaryUnconfirmedRecord() {
		UploadResult result = upload("EREF-2026-9215.zip", archive("keepboth-clean"), "POL-9215", null,
				DuplicateAction.KEEP_BOTH);

		assertFalse(duplicateConfirmed(result.posRecordId().toString()),
				"an explicit action without a collision must not flag the record");
		assertNull(duplicateOf(result.posRecordId().toString()));
	}

	@Test
	void keepBothStoresASecondLinkedCopyAndLeavesTheOriginalIntact() throws Exception {
		byte[] firstBytes = archive("keepboth-eref-1");
		UploadResult original = upload("EREF-2026-9220.zip", firstBytes, null, null, null);
		int records = recordCount();
		int jobs = rowCount("ingestion_job");
		int outbox = rowCount("outbox_event");
		Set<String> objects = objectKeySet();

		UploadResult copy = upload("EREF-2026-9220.zip", archive("keepboth-eref-2"), null, null,
				DuplicateAction.KEEP_BOTH);

		assertNotEquals(original.posRecordId(), copy.posRecordId());
		assertNotEquals(original.jobId(), copy.jobId());
		assertEquals(records + 1, recordCount());
		assertEquals(jobs + 1, rowCount("ingestion_job"), "the retained copy needs its own job");
		assertEquals(outbox + 1, rowCount("outbox_event"), "the retained copy needs its own outbox event");

		Set<String> created = new java.util.HashSet<>(objectKeySet());
		created.removeAll(objects);
		assertEquals(1, created.size(), "the retained copy needs its own archive");

		assertTrue(duplicateConfirmed(copy.posRecordId().toString()));
		assertEquals(original.posRecordId().toString(), duplicateOf(copy.posRecordId().toString()));
		assertFalse(duplicateConfirmed(original.posRecordId().toString()),
				"the original record must stay an ordinary active record");
		assertNull(duplicateOf(original.posRecordId().toString()));
		assertEquals(2, this.jdbcTemplate.queryForObject(
				"SELECT count(*) FROM pos_record WHERE deleted_at_epoch_ms IS NULL AND id IN (?, ?)",
				Integer.class, original.posRecordId().toString(), copy.posRecordId().toString()).intValue(),
				"the retained copy must not hide the original");
		assertArrayEquals(firstBytes, readAll(this.storage.get(objectKeyOf(original))),
				"the original archive must never be overwritten");
	}

	@Test
	void keepBothLinksThePolicyMatchWhenOnlyThePolicyCollides() {
		UploadResult original = upload("EREF-2026-9230.zip", archive("keepboth-policy-1"), "POL-9230", null, null);

		UploadResult copy = upload("EREF-2026-9231.zip", archive("keepboth-policy-2"), "POL-9230", null,
				DuplicateAction.KEEP_BOTH);

		assertEquals(original.posRecordId().toString(), duplicateOf(copy.posRecordId().toString()));
		assertTrue(duplicateConfirmed(copy.posRecordId().toString()));
	}

	@Test
	void keepBothWithSeparateErefAndPolicyMatchesLinksTheDeterministicEarliestRecord() {
		UploadResult erefOwner = upload("EREF-2026-9240.zip", archive("both-eref"), null, null, null);
		UploadResult policyOwner = upload("EREF-2026-9241.zip", archive("both-policy"), "POL-9240", null, null);

		UploadResult copy = upload("EREF-2026-9240.zip", archive("both-copy"), "POL-9240", null,
				DuplicateAction.KEEP_BOTH);

		String expected = this.jdbcTemplate.queryForObject(
				"SELECT id FROM pos_record WHERE id IN (?, ?) ORDER BY uploaded_at_epoch_ms ASC, id ASC LIMIT 1",
				String.class, erefOwner.posRecordId().toString(), policyOwner.posRecordId().toString());
		assertTrue(erefOwner.posRecordId().toString().equals(expected)
				|| policyOwner.posRecordId().toString().equals(expected));
		assertEquals(expected, duplicateOf(copy.posRecordId().toString()),
				"the link must be deterministic across reruns");
		assertTrue(duplicateConfirmed(copy.posRecordId().toString()));
		assertEquals(3, recordCount());
	}

	@Test
	void keepBothReplayReturnsTheRetainedCopyIdentifiersAndStoresNothingNew() throws Exception {
		byte[] firstBytes = archive("keepboth-replay-1");
		upload("EREF-2026-9250.zip", firstBytes, null, null, null);
		String key = "key-keepboth-1";
		UploadResult copy = upload("EREF-2026-9250.zip", archive("keepboth-replay-2"), null, key,
				DuplicateAction.KEEP_BOTH);
		int records = recordCount();
		Set<String> objects = objectKeySet();

		UploadResult replay = upload("EREF-2026-9250.zip", archive("keepboth-replay-2"), null, key,
				DuplicateAction.KEEP_BOTH);

		assertEquals(copy.posRecordId(), replay.posRecordId());
		assertEquals(copy.jobId(), replay.jobId());
		assertEquals(records, recordCount());
		assertEquals(objects, objectKeySet());
	}

	@Test
	void rejectUploadStillConflictsWhenOnlyAConfirmedCopyIsActive() {
		UploadResult original = upload("EREF-2026-9260.zip", archive("copy-only-1"), null, null, null);
		upload("EREF-2026-9260.zip", archive("copy-only-2"), null, null, DuplicateAction.KEEP_BOTH);
		softDelete(original.posRecordId().toString());
		int records = recordCount();

		IntakeException error = assertThrows(IntakeException.class, () -> upload("EREF-2026-9260.zip",
				archive("copy-only-3"), null, null, DuplicateAction.REJECT));

		assertEquals(IntakeException.Code.DUPLICATE_EREF_NUMBER, error.getCode(),
				"an explicit retained copy still blocks an ordinary upload");
		assertEquals(records, recordCount());
	}

	// ------------------------------------------------------------------
	// helpers
	// ------------------------------------------------------------------

	private UploadResult upload(String filename, byte[] zipBytes, String policyNumber, String key,
			DuplicateAction action) {
		return this.intakeService.intake(file(filename, zipBytes), policyNumber, key, action);
	}

	private static MockMultipartFile file(String filename, byte[] zipBytes) {
		return new MockMultipartFile("file", filename, "application/zip", zipBytes);
	}

	private void authenticate(String uploader) {
		SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
				new SecurityPrincipal(uploader, uploader + "@example.test", uploader), "n/a",
				List.of(new SimpleGrantedAuthority("ROLE_USER"))));
	}

	private int recordCount() {
		return rowCount("pos_record");
	}

	private int rowCount(String table) {
		return this.jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Integer.class).intValue();
	}

	/**
	 * Counts rows holding the key across all uploaders: the unique index is
	 * {@code (uploaded_by, upload_idempotency_key)}, so the expected count
	 * depends on how many uploaders used the key in the test.
	 */
	private int keyRowCount(String key) {
		return this.jdbcTemplate.queryForObject("SELECT count(*) FROM pos_record WHERE upload_idempotency_key = ?",
				Integer.class, key).intValue();
	}

	private String storedFingerprint(UploadResult result) {
		return this.jdbcTemplate.queryForObject(
				"SELECT upload_request_fingerprint FROM pos_record WHERE id = ?", String.class,
				result.posRecordId().toString());
	}

	private String objectKeyOf(UploadResult result) {
		return this.jdbcTemplate.queryForObject(
				"SELECT so.object_key FROM storage_object so JOIN pos_record pr ON pr.source_archive_id = so.id "
						+ "WHERE pr.id = ?",
				String.class, result.posRecordId().toString());
	}

	private boolean duplicateConfirmed(String posRecordId) {
		Object raw = this.jdbcTemplate.queryForObject("SELECT duplicate_confirmed FROM pos_record WHERE id = ?",
				Object.class, posRecordId);
		return "1".equals(String.valueOf(raw)) || "true".equalsIgnoreCase(String.valueOf(raw));
	}

	private String duplicateOf(String posRecordId) {
		return this.jdbcTemplate.queryForObject("SELECT duplicate_of_pos_record_id FROM pos_record WHERE id = ?",
				String.class, posRecordId);
	}

	private void softDelete(String posRecordId) {
		this.jdbcTemplate.update("UPDATE pos_record SET deleted_at_epoch_ms = ? WHERE id = ?",
				System.currentTimeMillis(), posRecordId);
	}

	private static byte[] archive(String marker) {
		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("documents/one.pdf", pdf(marker));
		try {
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			try (ZipOutputStream zip = new ZipOutputStream(out)) {
				for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
					zip.putNextEntry(new ZipEntry(entry.getKey()));
					zip.write(entry.getValue());
					zip.closeEntry();
				}
			}
			return out.toByteArray();
		}
		catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	private static byte[] pdf(String marker) {
		return ("%PDF-1.4\n% " + marker + "\n%%EOF\n").getBytes(StandardCharsets.UTF_8);
	}

	private static byte[] readAll(InputStream in) throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		byte[] buffer = new byte[8192];
		int n;
		while ((n = in.read(buffer)) != -1) {
			out.write(buffer, 0, n);
		}
		in.close();
		return out.toByteArray();
	}

	private static Set<String> objectKeySet() throws Exception {
		Set<String> keys = new java.util.HashSet<>();
		for (var result : adminClient.listObjects(ListObjectsArgs.builder().bucket(TEST_BUCKET).recursive(true)
				.build())) {
			keys.add(result.get().objectName());
		}
		return keys;
	}

}
