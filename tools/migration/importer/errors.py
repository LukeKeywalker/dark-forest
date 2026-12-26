"""Fail-closed error hierarchy for the M5 legacy importer.

Every importer failure raises an ImporterError with a CONTENT-FREE, closed reason code.
Raw row contents, event bodies, paths beyond the run dir and credentials are NEVER
embedded in error messages (synthetic-only discipline; no secrets, no private data).
"""


class ImporterError(Exception):
    """Base class. `code` is a closed vocabulary token safe for logs and reports."""

    def __init__(self, code: str, detail: str = ""):
        self.code = code
        self.detail = detail
        super().__init__(f"{code}: {detail}" if detail else code)


# Closed reason codes (stable tokens; the set is part of the importer.md contract).
CODES = {
    # guard / environment
    "guard-token-missing",
    "guard-token-malformed",
    "guard-token-changed",
    "guard-token-symlink",
    "grant-invalid",
    "pg-tracking-missing",
    "pg-tracking-malformed",
    "pg-tracking-mismatch",
    "container-not-running",
    "container-image-invalid",
    "container-id-malformed",
    "container-not-ours",
    "container-not-ready",
    "docker-unavailable",
    "psql-failed",
    "psql-timeout",
    # source (backup.sqlite)
    "source-missing",
    "source-not-regular",
    "source-symlink",
    "source-integrity",
    "source-schema",
    "source-sha256-mismatch",
    "source-sha256-unexpected",
    "source-too-large",
    # row validation (fail closed on ANY legacy row the new schema cannot represent)
    "event-invalid",
    "node-invalid",
    "managed-invalid",
    "meta-invalid",
    "row-limit-exceeded",
    # target (staging database)
    "target-migrations-incomplete",
    "target-migrations-unexpected",
    "target-not-empty",
    "target-table-missing",
    "database-flag-invalid",
    # transform / protocol
    "transform-error",
    "cycle-detected",
    "csv-field-invalid",
    "psql-output-overflow",
    # run dir / outputs (synthetic-only, fresh-only, never overwrite)
    "run-dir-invalid",
    "oracle-present",
    "output-exists",
    # report
    "report-write-failed",
    "equality-mismatch",
}
