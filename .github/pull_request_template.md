## Description

Brief description of changes

Fixes #(issue number)

## Type of Change

- [ ] Bug fix (non-breaking change which fixes an issue)
- [ ] New feature (non-breaking change which adds functionality)
- [ ] Breaking change (fix or feature that would cause existing functionality to not work as expected)
- [ ] Documentation update
- [ ] Refactoring (no functional changes)
- [ ] Performance improvement
- [ ] Test addition or update

## How Has This Been Tested?

Please describe the checks that you ran to verify your changes:

- [ ] Java modules build & pass (`mvn install` across `java-control-plane`, `desktop-ui`, `cli`)
- [ ] Python predictor tests pass (`cd python-predictor && pytest tests/ -v`)
- [ ] Web UI passes (`cd web-ui && npm run lint && npm audit`)
- [ ] Integration / live verification completed (list steps below)

**Manual Testing Steps:**
1. 
2. 
3. 

## Checklist

- [ ] My code follows the style and commit conventions of this project (see [CONTRIBUTING.md](../CONTRIBUTING.md))
- [ ] I have performed a self-review of my own code
- [ ] I have made corresponding changes to documentation (`README.md`, `SECURITY.md`, etc.)
- [ ] My changes generate no new compiler, linter, or Dependabot warnings
- [ ] I have added tests that verify my fix or feature against real components
- [ ] New and existing tests pass with JaCoCo coverage gates met (`55%` core / `30%` desktop-ui)
- [ ] I have updated `CHANGELOG.md` under `[Unreleased]`
- [ ] All metrics represent real telemetry (`cpu_available=false` when unavailable, never fabricated)
- [ ] Thread safety & gRPC/mTLS invariants considered (`ConcurrentHashMap.compute`, server fencing, no plaintext tokens in proto/logs)

## Screenshots (if applicable)

Add screenshots to help explain your changes (especially for UI changes)

## Additional Context

Add any other context about the pull request here
