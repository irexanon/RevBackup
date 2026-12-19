Place real Swift Backup v5.1.1 part files (e.g., app, splits, libs, dat, extdat, exp, med)
in this directory to run SwiftSampleConformanceTest against them.

If the sample is encrypted, pass its passphrase via:
  -Dswift.sample.passphrase=<password>
or environment variable:
  SWIFT_SAMPLE_PASSPHRASE=<password>

When no sample file is present (ignoring dotfiles and this README.txt),
testRealSwiftSampleConformance() skips cleanly with a message.
