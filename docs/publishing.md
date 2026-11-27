# Publish the Android SDK

The library coordinate is `org.dtelecom:rtc-android`. The version in `rtc/publication.gradle` identifies both the Maven release and the corresponding Git tag. Maven Central versions are immutable.

1. Use a publisher account with access to the verified `org.dtelecom` namespace in the Central Portal. Configure GnuPG with the project's release signing key and make the public key available through a Central-supported keyserver. The Gradle signing plugin invokes GnuPG. If the keyring holds multiple keys, select the release key with `-Psigning.gnupg.keyName=<fingerprint>`.
2. From the release revision, run `./gradlew :rtc:testDebugUnitTest :examples:rooms:assembleRelease :rtc:centralBundle`. The bundle includes the AAR, Maven and Gradle metadata, sources, API documentation, detached PGP signatures and checksums. The output is `rtc/build/distributions/rtc-android-<version>-central.zip`.
3. Install the staged coordinate in an independent Android project. Add the local `rtc/build/stagingRepository` as a Maven repository alongside `google()` and `mavenCentral()`. Use `implementation("org.dtelecom:rtc-android:<version>")` and exercise a room with the new build.
4. Verify the bundle’s detached signatures with the intended release-key fingerprint. Upload the ZIP in the Central Portal, inspect validation and explicitly publish the deployment. Tag the same revision in Git. Verify resolution in a clean project using `google()` and `mavenCentral()` before announcing the version.

[Central namespace registration](https://central.sonatype.org/register/namespace/) · [Signing requirements](https://central.sonatype.org/publish/requirements/gpg/) · [Upload a bundle](https://central.sonatype.org/publish/publish-portal-upload/)
