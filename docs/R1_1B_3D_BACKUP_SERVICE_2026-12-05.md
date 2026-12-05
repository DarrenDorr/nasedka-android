# R1.1b-3d candidate — integrated backup service / early -4 tests
05.12.2026. Base a9c371bdb5c52d3b134041bea3f248542718a407, verified 117/117. User requests larger packages. NOT_RUN.

RestoreBackupService combines actual startup validation, coordinator ticket, SQLite v2, canonical portable settings, JSON v1, previous backup, staging and RestoreProtocol. Input bytes bounded 24 MiB, cloned, UTF-8 strict, checked root/settings before reservation (row/relationship checks in staging). No public UUID in export; target UUID local. Snapshot under reserved SNAPSHOT, immutable bytes returned after lease release; future SAF write outside. RESTORE ticket required and wrong-kind ticket not consumed. Real SQLite files checkpointed/closed under external exclusive contract, both schemas and relations checked, snapshot written to fixed private previous path via durable temp+rename. New incoming pair created without replacing existing files, populated via existing strict importer, validated, and durable restore protocol invoked. FinishVerified only after NONE and actual pair/settings verification. Failure after claiming RESTORE is conservative RECOVERY_REQUIRED, even if staging failed before PENDING. Startup validates existing pair. Known orphan work with durable NONE and verified live pair is archived by atomic rename to unique private directory before another attempt; no silent deletion. Unknown work files, live replacement temp and ambiguous init remain blocked. Archive retention/storage policy not yet implemented; no arbitrary auto-delete.

Five real Android tests:
- fullPortableRoundTripPreservesLinksAndReissuesGeneration
- snapshotReservationBlocksConcurrentMutationAndWrongKindCannotConsume
- inputValidationDoesNotAcquireOrMutateLiveData
- candidateCopiesInputAndIgnoresImportedGeneration
- failedStagingBlocksAccessAndPreservesEvidenceThenRetryArchivesIt

Round-trip uses actual 14 tables, linked synthetic rows and settings, stale token, previous snapshot, generation. No actual SAF provider or Activity lifecycle exercised. Snapshot/restore service not wired; caller exclusivity is still an external prerequisite, no runtime coverage of A01–A13. Snapshot exceptions release lease per existing coordinator contract; production must distinguish integrity failures and invalidate READY if unresolved. Production startup and deferred routing, interrupted initialization, archive management, full concurrency/actual device remain open. No release/merge. 122 target checks (44 JVM, 69 ordinary Android, 7 actual process cases, 2 ENOSPC). Exact CI test gate extended. 

## Verified service baseline
122/122 PASS on f09bf3baa5a7bce1f1c94c9b277867ddee85bda9; [evidence](../security/evidence/R1_1B_3D_SERVICE_FINAL_2026-12-05.json). New joint runtime candidate [report](R1_1B_3D_RUNTIME_2026-12-05.md).
