# Agent Instructions

## Domain & Standards

- Read [`CODING_STANDARDS.md`](CODING_STANDARDS.md) for non-mechanical judgment calls.
- Read [`GLOSSARY.md`](GLOSSARY.md) and relevant [`docs/adr/`](docs/adr/) before naming or designing domain changes; flag conflicts as `Contradicts ADR-XXXX`.
- Default base branch: `master`. Issues and specs live in GitHub Issues.

## Verification

- Targeted tests: `./gradlew test --tests "luna.pkg.TargetTest" --console=plain -q`
- Pre-commit: `./gradlew formatKotlin lintCodingStandards test --tests "luna.modified.*" --console=plain -q` (run `./gradlew tightenCodingStandardsBaselines --console=plain -q` if Rule 10/12 baselines shrink).
- Full check: `./gradlew formatKotlin check --console=plain -q` and `docker build -t luna:ci-test .`.
