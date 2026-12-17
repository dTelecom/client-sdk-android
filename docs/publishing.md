# Publish the Android SDK

The library coordinate is `org.dtelecom:rtc-android`. The version in `rtc/publication.gradle` identifies both the Maven release and the corresponding Git tag. Maven Central versions are immutable.

1. Use a publisher account with access to the verified `org.dtelecom` namespace in the Central Portal. Configure GnuPG with the project's release signing key and make the public key available through a Central-supported keyserver. The Gradle signing plugin invokes GnuPG. If the keyring holds multiple keys, select the release key with `-Psigning.gnupg.keyName=<fingerprint>`.
2. From the release revision, run `./gradlew :rtc:testDebugUnitTest :examples:rooms:assembleRelease :rtc:centralBundle`. The bundle includes the AAR, Maven and Gradle metadata, sources, API documentation, detached PGP signatures and checksums. The output is `rtc/build/distributions/rtc-android-<version>-central.zip`.
3. Install the staged coordinate in an independent Android project. Add the local `rtc/build/stagingRepository` as a Maven repository alongside `google()` and `mavenCentral()`. Use `implementation("org.dtelecom:rtc-android:<version>")` and exercise a room with the new build.
4. Verify the bundle’s detached signatures with the intended release-key fingerprint. Upload the ZIP in the Central Portal, inspect validation and explicitly publish the deployment. Tag the same revision in Git. Verify resolution in a clean project using `google()` and `mavenCentral()` before announcing the version.

[Central namespace registration](https://central.sonatype.org/register/namespace/) · [Signing requirements](https://central.sonatype.org/publish/requirements/gpg/) · [Upload a bundle](https://central.sonatype.org/publish/publish-portal-upload/)

## Release checks

**Android runtime security** scans the SDK's resolved release runtime graph on pull requests, main pushes, daily and on demand. Run these commands locally with the Android SDK, jq and curl installed.

```sh
./gradlew --no-daemon :rtc:runtimeInventory
bash security/audit.sh
```

Gradle records the selected direct and transitive Maven components in `rtc/build/security/inventory.json`. [OSV](https://google.github.io/osv.dev/post-v1-querybatch/) matches those coordinates to advisories. Affected components, unresolved dependencies, failed requests and incomplete responses stop the check. Review the workflow artifact for the inventory and advisory IDs. The runtime inventory excludes build plugins, test packages and example-only dependencies.

### Before signing

1. Run the workflow manually on the release branch with both inputs blank. It also runs unit tests and builds an unsigned release AAR and the POM. Verify the commit matches the candidate. Require the Rooms emulator tests on the same revision.
2. Match the [WebRTC SDK build](https://github.com/webrtc-sdk/android/releases) to its native WebRTC revision. Review upstream patches and [Chrome security releases](https://chromereleases.googleblog.com/) for applicable native issues. OSV may miss code embedded in the WebRTC AAR. Coordinate native changes with iOS and React Native. Test real devices for media, encrypted calls and reconnects.
3. Obtain explicit approval for the version and commit. Keep the signing key on the trusted release machine. Use the publishing steps above and verify all detached signatures against the approved fingerprint. Record the signed bundle's AAR SHA-256 before upload. Save the commit, inventory, native review and test evidence with the release record. Workflow artifacts expire after 30 days. The checks have no signing or upload credentials.

### After publication

Run the workflow manually with the exact published version and lowercase SHA-256 of the approved staged AAR. The independent consumer resolves from Maven Central, checks the AAR hash and scans the full selected graph. For a local check, run the following and compare the SDK entry in `SHA256SUMS` to the approved digest.

```sh
./gradlew --no-daemon -p security/consumer runtimeInventory -PsdkVersion=1.0.1
bash security/audit.sh security/consumer/build/security
cat security/consumer/build/security/SHA256SUMS
```

Replace the example version with the approved one. Tag only the approved commit and verify a clean Android app against the published SDK before announcing it.
