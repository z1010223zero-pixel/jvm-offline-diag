# Histogram fixtures

- `arrays.txt`, `mismatch.txt`, `malformed.txt`: `SYNTHETIC_EDGE_CASE` offline examples covering module suffixes, instance total mismatch, and nonnumeric counts.
- `jdk17_real_histo.txt`: `REAL_HOTSPOT_JDK17_CAPTURE` captured via `jcmd <pid> GC.class_histogram` from OpenJDK `17.0.21.1` (`linux/amd64`, 189 classes, `Total 23310 1061176`, including equal-bytes ties).
