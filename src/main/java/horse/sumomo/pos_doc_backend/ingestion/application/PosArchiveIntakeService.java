package horse.sumomo.pos_doc_backend.ingestion.application;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import tools.jackson.databind.json.JsonMapper;

import horse.sumomo.pos_doc_backend.ingestion.archive.ArchiveFilenameParser;
import horse.sumomo.pos_doc_backend.ingestion.archive.ArchiveValidationException;
import horse.sumomo.pos_doc_backend.ingestion.archive.BoundedUploadSpooler;
import horse.sumomo.pos_doc_backend.ingestion.archive.SpooledUpload;
import horse.sumomo.pos_doc_backend.ingestion.archive.ValidatedArchive;
import horse.sumomo.pos_doc_backend.ingestion.archive.ZipArchiveValidator;
import horse.sumomo.pos_doc_backend.ingestion.messaging.IngestionRequestedMessage;
import horse.sumomo.pos_doc_backend.infrastructure.minio.MinioObjectStorage;
import horse.sumomo.pos_doc_backend.infrastructure.minio.ObjectStorageException;
import horse.sumomo.pos_doc_backend.persistence.normalization.MetadataNormalizer;

import com.yourcompany.pos.api.model.DuplicateAction;

/**
 * Orchestrates one secure ZIP intake request.
 *
 * <p>Owns, in order: request validation (multipart part, content type,
 * filename/eRef, optional policy number), bounded spooling with SHA-256,
 * ZIP/PDF validation, identifier and PII-free object-key generation, the
 * MinIO upload, the single database transaction via
 * {@link IntakeDatabaseService}, and scoped MinIO compensation when the
 * database transaction fails.
 *
 * <p>Two upload-protocol concerns are orchestrated here, and only here:
 * <ul>
 * <li><b>Idempotency.</b> A validated {@code Idempotency-Key} is bound to the
 * authenticated uploader and to a canonical payload fingerprint. The archive is
 * spooled, hashed, and validated <em>before</em> any replay decision, so a
 * replay never stores the archive a second time, never creates a second job or
 * outbox event, and returns the original identifiers even if the record has
 * since been soft-deleted or its job has advanced. Key scope is the uploader,
 * so two users may use the same key independently. A concurrent duplicate key
 * is settled by the database unique index: the loser compensates its own
 * MinIO object and returns the committed winner (409 only on a fingerprint
 * mismatch); there is no process-local lock and the winner is never deleted.</li>
 * <li><b>Duplicate handling.</b> {@code REJECT} (default) keeps the existing
 * 409 behaviour for ordinary normalized eRef and policy collisions. {@code
 * KEEP_BOTH} records a separate, independently searchable record and archive,
 * flagged as an explicit duplicate and linked to one deterministic existing
 * record; the existing record is never overwritten or hidden.</li>
 * </ul>
 *
 * <p>It never publishes to RabbitMQ; the outbox relay does that separately.
 * It never buffers the archive in heap memory: the spooler and the MinIO
 * adapter stream the file. No PII (filename, eRef, policy number, uploader,
 * hash, idempotency key, fingerprint, or bytes) is logged; only generated
 * UUIDs and stable categories.
 */
@Service
public class PosArchiveIntakeService {

	static final Set<String> ALLOWED_CONTENT_TYPES = Set.of("application/zip", "application/x-zip-compressed",
			"application/octet-stream");

	private static final Logger log = LoggerFactory.getLogger(PosArchiveIntakeService.class);

	private static final String ARCHIVE_CONTENT_TYPE = "application/zip";

	/**
	 * Bounded retries for a late uniqueness conflict under {@code KEEP_BOTH};
	 * SQLite remains the authority, this only absorbs one interleaved upload.
	 */
	private static final int MAX_PERSIST_ATTEMPTS = 3;

	private final BoundedUploadSpooler spooler;
	private final ZipArchiveValidator validator;
	private final MinioObjectStorage storage;
	private final IntakeDatabaseService databaseService;
	private final CurrentUploaderProvider uploaderProvider;
	private final UploadReplayLookup replayLookup;
	private final JsonMapper jsonMapper;
	private final String contextPath;

	public PosArchiveIntakeService(BoundedUploadSpooler spooler, ZipArchiveValidator validator,
			MinioObjectStorage storage, IntakeDatabaseService databaseService,
			CurrentUploaderProvider uploaderProvider, UploadReplayLookup replayLookup, JsonMapper jsonMapper,
			@Value("${server.servlet.context-path:/api/v1}") String contextPath) {
		this.spooler = spooler;
		this.validator = validator;
		this.storage = storage;
		this.databaseService = databaseService;
		this.uploaderProvider = uploaderProvider;
		this.replayLookup = replayLookup;
		this.jsonMapper = jsonMapper;
		this.contextPath = contextPath;
	}

	/**
	 * Accepts and persists one upload request with the legacy protocol: no
	 * idempotency key and default {@code REJECT} duplicate handling.
	 *
	 * <p>Equivalent to {@code intake(file, policyNumber, null, null)}; kept for
	 * existing callers and tests.
	 *
	 * @param file           the multipart {@code file} part
	 * @param policyNumber   optional policy number
	 * @return the persisted POS record and job identifiers
	 * @throws IntakeException          with a stable problem code
	 * @throws ArchiveValidationException with a stable category
	 */
	public UploadResult intake(MultipartFile file, String policyNumber) {
		return intake(file, policyNumber, null, null);
	}

	/**
	 * Accepts and persists one upload request with the full WRO-001 protocol.
	 *
	 * @param file             the multipart {@code file} part
	 * @param policyNumber     optional policy number
	 * @param idempotencyKey   optional client key bound to this uploader and
	 *             payload; {@code null} disables replay handling
	 * @param duplicateAction  {@code REJECT} (default when {@code null}) or
	 *             {@code KEEP_BOTH}
	 * @return the persisted (or, on a replay, original) POS record and job
	 *         identifiers
	 * @throws IntakeException with {@code INVALID_IDEMPOTENCY_KEY},
	 *             {@code IDEMPOTENCY_KEY_REUSED}, {@code DUPLICATE_EREF_NUMBER},
	 *             {@code DUPLICATE_POLICY_NUMBER}, or another stable code
	 * @throws ArchiveValidationException with a stable category
	 */
	public UploadResult intake(MultipartFile file, String policyNumber, String idempotencyKey,
			DuplicateAction duplicateAction) {
		if (file == null || file.isEmpty()) {
			throw new IntakeException(IntakeException.Code.MISSING_FILE);
		}
		// Key syntax is validated first: a malformed key must never reach
		// storage or the database, and its value is never echoed back.
		String key = IdempotencyKeys.normalize(idempotencyKey);
		DuplicateAction action = duplicateAction == null ? DuplicateAction.REJECT : duplicateAction;

		ArchiveFilenameParser.ParsedFilename parsed = parseFilename(file.getOriginalFilename());
		String displayPolicy = validatePolicyNumber(policyNumber);
		String contentType = validateContentType(file.getContentType());

		// Spool, hash, and validate before any replay decision: an invalid
		// archive must fail identically on a replay, and a replay must never
		// store the archive again.
		try (SpooledUpload spooled = spool(file, spooler)) {
			ValidatedArchive validated = this.validator.validate(spooled.getTempPath(),
					spooled.getByteCount());

			String uploader = this.uploaderProvider.currentUploader();
			String normalizedPolicy = displayPolicy == null ? null : MetadataNormalizer
					.normalizeIdentifier(displayPolicy);
			String fingerprint = key == null ? null : UploadRequestFingerprint.of(spooled.getSha256(), spooled.getByteCount(),
					parsed.safeFilename(), parsed.normalizedEref(), displayPolicy, action);

			if (key != null) {
				UploadResult replayed = this.replayLookup.findReplayCandidate(uploader, key)
						.map(candidate -> replayOrReject(candidate, fingerprint))
						.orElse(null);
				if (replayed != null) {
					// No new object, record, job, or outbox event.
					log.info("Upload replayed for existing request: posRecordId={}, jobId={}",
							replayed.posRecordId(), replayed.jobId());
					return replayed;
				}
			}

			// KEEP_BOTH resolves the deterministic existing record up front, in a
			// read-only transaction, so the write transaction only inserts.
			UUID duplicateOf = action == DuplicateAction.KEEP_BOTH
					? this.replayLookup.findDeterministicActiveDuplicate(parsed.normalizedEref(), normalizedPolicy)
					: null;

			Instant requestedAt = Instant.now();
			UUID storageObjectId = UUID.randomUUID();
			UUID posRecordId = UUID.randomUUID();
			UUID jobId = UUID.randomUUID();
			UUID outboxEventId = UUID.randomUUID();
			String objectKey = "archives/" + posRecordId + "/" + storageObjectId + ".zip";

			IngestionRequestedMessage message = IngestionRequestedMessage.of(outboxEventId, jobId, posRecordId,
					requestedAt);
			String payloadJson = this.jsonMapper.writeValueAsString(message);

			UploadCommand command = new UploadCommand(parsed.safeFilename(), parsed.displayEref(),
					displayPolicy, ARCHIVE_CONTENT_TYPE, spooled.getTempPath(), spooled.getByteCount(),
					spooled.getSha256(), validated.pdfCount(), uploader, requestedAt, storageObjectId,
					posRecordId, jobId, outboxEventId, objectKey, payloadJson, key, fingerprint,
					duplicateOf != null, duplicateOf);

			try {
				uploadToMinIO(command);
			}
			catch (ObjectStorageException e) {
				// No database rows were created; nothing to compensate.
				log.warn("Intake failed at storage upload (category=storage-failure); posRecordId={}, jobId={}",
						posRecordId, jobId);
				throw new IntakeException(IntakeException.Code.INGESTION_INTAKE_FAILED, e);
			}

			UploadResult result = persistWithProtocol(command, key, action, parsed.normalizedEref(),
					normalizedPolicy);

			log.info("Intake accepted: posRecordId={}, jobId={}, pdfCount={}", result.posRecordId(),
					result.jobId(), validated.pdfCount());
			return result;
		}
	}

	/**
	 * Verifies a replay candidate against the current payload fingerprint.
	 */
	private static UploadResult replayOrReject(UploadReplayLookup.ReplayCandidate candidate, String fingerprint) {
		if (!UploadRequestFingerprint.matches(candidate.fingerprint(), fingerprint)) {
			// Same key, different payload: stable 409, nothing written.
			throw new IntakeException(IntakeException.Code.IDEMPOTENCY_KEY_REUSED);
		}
		return new UploadResult(candidate.posRecordId(), candidate.jobId());
	}

	/**
	 * Runs the single write transaction, handling the two races the database can
	 * report. Compensation always targets <em>this</em> request's own object key
	 * (derived from its own fresh UUIDs), so a concurrent winner's archive is
	 * never deleted.
	 */
	private UploadResult persistWithProtocol(UploadCommand command, String key, DuplicateAction action,
			String normalizedEref, String normalizedPolicy) {
		UploadCommand current = command;
		for (int attempt = 1; attempt <= MAX_PERSIST_ATTEMPTS; attempt++) {
			try {
				this.databaseService.persist(current);
				return new UploadResult(current.posRecordId(), current.jobId());
			}
			catch (UploadConflictException conflict) {
				if (key != null) {
					// A same-key winner can be seen by the ordinary identifier
					// pre-check before the key constraint itself is reached.
					UploadReplayLookup.ReplayCandidate winner;
					try {
						winner = this.replayLookup.findReplayCandidate(current.uploaderSubject(), key)
								.orElse(null);
					}
					catch (RuntimeException lookupFailure) {
						compensateMinIO(current, lookupFailure);
						throw lookupFailure;
					}
					if (winner != null) {
						deleteOwnStorageObject(current);
						return replayOrReject(winner, current.requestFingerprint());
					}
				}

				if ((conflict.kind() == UploadConflictException.Kind.DUPLICATE_EREF
						|| conflict.kind() == UploadConflictException.Kind.DUPLICATE_POLICY)
						&& action == DuplicateAction.KEEP_BOTH && attempt < MAX_PERSIST_ATTEMPTS) {
					// A colliding record was committed between the pre-check and
					// the insert. An explicit KEEP_BOTH retries in a fresh
					// transaction as a retained duplicate, reusing the same
					// identifiers and the already-uploaded archive object, so no
					// orphan object and no second upload can appear.
					UUID existing = this.replayLookup.findDeterministicActiveDuplicate(normalizedEref,
							normalizedPolicy);
					if (existing != null && !existing.equals(current.duplicateOfPosRecordId())) {
						log.info("Retrying intake as an explicit retained duplicate: posRecordId={}",
								current.posRecordId());
						current = current.withExplicitDuplicate(existing);
						continue;
					}
				}
				compensateMinIO(current, conflict);
				throw conflict;
			}
			catch (RuntimeException e) {
				compensateMinIO(current, e);
				throw e;
			}
		}
		throw new IntakeException(IntakeException.Code.INGESTION_INTAKE_FAILED);
	}

	/**
	 * Returns the external base path for building the {@code Location}
	 * header of the upload response.
	 */
	public String contextPath() {
		return this.contextPath;
	}

	private static ArchiveFilenameParser.ParsedFilename parseFilename(String originalFilename) {
		try {
			return ArchiveFilenameParser.parse(originalFilename);
		}
		catch (ArchiveValidationException e) {
			if (e.getCategory() == ArchiveValidationException.Category.INVALID_ARCHIVE_FILENAME) {
				throw new IntakeException(IntakeException.Code.INVALID_ARCHIVE_FILENAME, e);
			}
			throw e;
		}
	}

	private static String validatePolicyNumber(String policyNumber) {
		if (policyNumber == null) {
			return null;
		}
		if (!policyNumber.matches(".*\\S.*")) {
			throw new IntakeException(IntakeException.Code.INVALID_POLICY_NUMBER);
		}
		try {
			horse.sumomo.pos_doc_backend.persistence.normalization.MetadataNormalizer
					.normalizeIdentifier(policyNumber);
		}
		catch (IllegalArgumentException e) {
			throw new IntakeException(IntakeException.Code.INVALID_POLICY_NUMBER, e);
		}
		return policyNumber;
	}

	private static String validateContentType(String contentType) {
		if (contentType == null || contentType.isBlank()) {
			// A missing content type is allowed; the ZIP signature and parser
			// are authoritative.
			return ARCHIVE_CONTENT_TYPE;
		}
		String normalized = contentType.split(";")[0].trim().toLowerCase(java.util.Locale.ROOT);
		if (!ALLOWED_CONTENT_TYPES.contains(normalized)) {
			throw new IntakeException(IntakeException.Code.UNSUPPORTED_ARCHIVE_TYPE);
		}
		return ARCHIVE_CONTENT_TYPE;
	}

	/**
	 * Spools the multipart stream, closing the request stream only if this
	 * method opened it. The servlet container owns multipart cleanup, so the
	 * source stream is left open for the container; only the spooler's own
	 * temp file is closed by the caller's try-with-resources.
	 */
	private static SpooledUpload spool(MultipartFile file, BoundedUploadSpooler spooler) {
		try (InputStream in = file.getInputStream()) {
			return spooler.spool(in);
		}
		catch (IOException e) {
			throw new IntakeException(IntakeException.Code.INGESTION_INTAKE_FAILED, e);
		}
	}

	private void uploadToMinIO(UploadCommand command) {
		try (InputStream in = Files.newInputStream(command.spooledPath())) {
			this.storage.put(command.objectKey(), in, command.compressedBytes(), ARCHIVE_CONTENT_TYPE);
		}
		catch (IOException e) {
			throw new ObjectStorageException("Failed to open spooled archive for upload", e);
		}
	}

	/**
	 * Deletes only the newly generated MinIO object when the database
	 * transaction fails. Compensation failure preserves the original cause
	 * and logs a sanitized orphan-recovery warning (the object key is
	 * UUID-only and may be logged for this purpose).
	 */
	private void compensateMinIO(UploadCommand command, RuntimeException original) {
		deleteOwnStorageObject(command);
		// Propagate the original categorized error; if it is not already an
		// IntakeException, wrap it.
		if (original instanceof IntakeException) {
			throw (IntakeException) original;
		}
		if (original instanceof ArchiveValidationException ave) {
			throw rethrowValidation(ave);
		}
		throw new IntakeException(IntakeException.Code.INGESTION_INTAKE_FAILED, original);
	}

	/**
	 * Deletes only the object this request uploaded. Object keys are derived
	 * from freshly generated UUIDs, so this can never touch another request's
	 * archive (in particular never a concurrent idempotency winner's). Failure
	 * is logged with the UUID-only object key and swallowed: the caller-visible
	 * outcome must stay the original protocol error.
	 */
	private void deleteOwnStorageObject(UploadCommand command) {
		try {
			this.storage.delete(command.objectKey());
			log.debug("Compensated storage object after intake failure; posRecordId={}",
					command.posRecordId());
		}
		catch (ObjectStorageException compensationFailure) {
			log.warn("Orphaned MinIO object after intake failure (category=compensation-failed); "
					+ "objectKey={}", command.objectKey());
		}
	}

	private static ArchiveValidationException rethrowValidation(ArchiveValidationException e) {
		return e;
	}

}
