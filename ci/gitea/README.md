# Android Gitea runner

Register a dedicated repository runner with the label
`fleet-android-ci:docker://fleet-android-ci:1`. Its jobs use disposable Docker
volumes, no host mounts, no Docker socket and no signing credentials. Select
a dedicated bridge network that can reach the public Gitea and GitFlic sites.
Use Gitea runner 5.2.0 with these settings and run it as a persistent service.

```yaml
runner:
  capacity: 1
  labels:
    - fleet-android-ci:docker://fleet-android-ci:1
cache:
  enabled: false
container:
  docker_host: "-"
  force_pull: false
  privileged: false
  require_docker: true
  options: --security-opt=no-new-privileges
  valid_volumes: []
  network: fleet-android-ci
```

## Build the image

Use a private build directory. Copy this directory's Dockerfile, Python files
and checksum list into it, plus only these inputs.

* `operator.gpg` is a minimal public export of the trusted release tag key.
  Verify its fingerprint out of band. Do not mount a home directory or keyring.
* `actions/` holds checkout 4.2.2, upload-artifact 4.2.0 and download-artifact
  4.0.1. The image verifies the bundles before adapting the two artifact
  clients to respect Gitea installations under a URL prefix. Checkout itself
  uses Git over anonymous HTTPS to preserve that prefix.
* `android/java/` contains JDK 21. `android/sdk/` contains platform 36,
  platform-tools, licenses and build-tools 35 and 36. `android/gradle/` has
  the wrapper distribution and the public modules-2 dependency cache for
  Gradle 8.11.1. Prime a clean isolated Gradle home from the public project.
  Copy only `wrapper/dists/gradle-8.11.1-bin`, `caches/modules-2/files-2.1`
  and `caches/modules-2/metadata-2.107`. Exclude properties and all operator data.

Build with `docker build --network=none -t fleet-android-ci:1 .` after
provisioning the pinned base image. Rebuild when changing dependencies, the
checkout helper, tag verification key, artifact adapters or fallback driver.
The workflow uses the checked-out qualification driver if present. The image
copy supports resuming earlier signed releases that predate this workflow.

## Checks and recovery

Use a fast-forward merge into `main` to keep the tested revision. Require
`Fleet Worker Android / Build (pull_request)` and
`Fleet Worker Android / Smoke tests (pull_request)`. Keep publication access
limited to the native job token of the tagged deploy job. The only other
credentials needed by the runner daemon are its repository registration.

If the signing pipeline is delayed, the deploy step waits with backoff.
Recover the original GitFlic job for that same commit or cancel the waiting
run and dispatch the same tag on main once the signed bundle is ready.
If another mirror has already published, matching assets are checked in
place. A changed artifact under an existing version is rejected. Investigate
and use a new version for a different payload.
