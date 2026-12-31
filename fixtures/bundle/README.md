All data here is hand-written synthetic test input. No production or live capture is claimed. Secret markers are fake. Run from the repository root using the README classpath.

- Incident uses threads.txt, incident.log, profile.folded and classes.txt. Matching declarations and nearby times allow evidence links only. The lock cycle belongs to the thread report.
- Mismatch replaces profile.folded with other.folded. The JVM ID changes while host, clock, PID and a method match. Expect CROSS_ARTIFACT_INCOMPARABLE with exit 0.
- Missing metadata uses unchanged synthetic fixtures ../flame/recursive.folded and ../histo/arrays.txt. Their origins are independent. Expect UNVERIFIED_CORRELATION.
- Empty case invokes just bundle (no files). Expect usage on stderr, empty stdout and exit 2.
