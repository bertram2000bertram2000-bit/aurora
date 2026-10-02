# Aurora 1.10.2

The native SearXNG installer disabled build isolation but omitted setuptools-scm. As a result, msgspec 0.21.1 source metadata reported version 0.0.0 and pip rejected it. The installer now supplies the package's declared setuptools>=80 and setuptools-scm>=8 build dependencies and installs the required msgspec version explicitly. It preserves the pinned lxml 6.1.3 and supplies native XML libraries for its generated C build.

Failed incomplete installs at the pinned SearXNG commit are resumed in place. Existing active search files are backed up before activation. Long steps retain deadlines; failed installs stop before activation. Search restore keeps installed Termux packages and installation folders.

For the phone already running Aurora 1.10.1, download aurora-search-repair-fixed.sh and run `bash ~/storage/downloads/aurora-search-repair-fixed.sh`. The existing APK can use the repaired installation. Building 1.10.2 embeds the corrected setup command.

Host verification reproduces msgspec 0.0.0 metadata without setuptools-scm and verifies 0.21.1 metadata after adding it. Host installer checks cover failures, activation, restore, lock exclusion and stale PID handling. These checks do not replace installation on Android.
