`driver.go`, `utils.c`, `utils.h` and `arrow-adbc/adbc.h` are rendered by `generate.sh` from
[Apache Arrow ADBC](https://github.com/apache/arrow-adbc) (Copyright The Apache Software Foundation), licensed under the
[Apache License 2.0](http://www.apache.org/licenses/LICENSE-2.0); each keeps its header. The change made to them: this
repository's driver in place of ADBC's, and its name in the exported symbols. The rest of this repository is MIT.
