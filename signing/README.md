# Stable APK signing

The PKCS#12 keystore in this folder is encrypted with a randomly generated 256-bit password. The password is intentionally not stored in this public repository.

To enable stable APK updates, add a GitHub Actions repository secret named `IPHOTO_SIGNING_PASSWORD` containing the password provided privately by the project maintainer. The Android build workflow will then decode this keystore and use it to sign every debug APK with the same certificate.

Do not publish the password or replace this keystore. Losing the password means future APKs cannot be signed as updates to already-installed builds.
