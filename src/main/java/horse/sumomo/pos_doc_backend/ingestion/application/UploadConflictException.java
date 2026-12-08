package horse.sumomo.pos_doc_backend.ingestion.application;

/**
 * A database uniqueness conflict raised by {@link IntakeDatabaseService},
 * carrying <em>which</em> constraint fired so {@link PosArchiveIntakeService}
 * can decide the protocol-level outcome.
 *
 * <p>It extends {@link IntakeException}, so every existing caller, advice
 * method, and test that catches or maps an {@link IntakeException} keeps
 * working unchanged and still sees the original stable code, HTTP status, and
 * PII-free detail. Only the intake orchestrator inspects {@link #kind()}:
 * <ul>
 * <li>{@link Kind#IDEMPOTENCY_KEY}: another request committed the same
 * {@code (uploaded_by, upload_idempotency_key)} first. This request is the
 * loser: it compensates its own storage object and returns the committed
 * winner's identifiers (or a 409 on a fingerprint mismatch).</li>
 * <li>{@link Kind#DUPLICATE_EREF} / {@link Kind#DUPLICATE_POLICY}: a colliding
 * active record appeared after the advisory pre-check. Under
 * {@code KEEP_BOTH} the orchestrator retries the same command as an explicit
 * duplicate; under {@code REJECT} the 409 is the client-visible answer.</li>
 * <li>{@link Kind#UNKNOWN}: never interpreted; surfaces as the wrapped stable
 * failure.</li>
 * </ul>
 *
 * <p>No constraint text, column value, or SQL is retained in any
 * client-visible string.
 */
public class UploadConflictException extends IntakeException {

	private static final long serialVersionUID = 1L;

	/**
	 * The constraint family that rejected the write.
	 */
	public enum Kind {
		DUPLICATE_EREF,
		DUPLICATE_POLICY,
		IDEMPOTENCY_KEY,
		UNKNOWN
	}

	private final Kind kind;

	public UploadConflictException(Code code, Kind kind) {
		super(code);
		this.kind = kind;
	}

	public UploadConflictException(Code code, Kind kind, Throwable cause) {
		super(code, cause);
		this.kind = kind;
	}

	public Kind kind() {
		return this.kind;
	}

}
