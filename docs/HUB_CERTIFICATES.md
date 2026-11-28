# SmartManager License Hub certificates (additive)

Since this change the app accepts a **License Hub certificate** in addition to its existing `WSS1` licenses.
Nothing about `WSS1` licenses, stop codes (`WSC1`), revisions or the activation record changed. A legacy license that is active **always wins**.
The app still has **no INTERNET permission** and never contacts the Hub.

## Flow (offline for the customer)
1. Customer opens *License → request code* (the existing `WSR1…` code) and sends it to the seller, as today.
2. Seller verifies the customer, then in the Hub: *Licenses → Manage → Offline activation* → paste the code → copy the certificate.
3. Customer pastes the certificate into the existing *License* field. It is verified offline (ES256, Hub public key embedded at build time),
   must be for this product (`com.smartmanager.whatsappshoot.lifetime`) **and this installation's key**, and is stored beside the legacy record.

## Rules
* Lifetime certificates have no end. Term certificates run to the license end; renewal = a newly issued certificate (older ones never replace newer ones).
* Device-bound: a copied certificate, a new phone, reinstall or lost Keystore key → not active until the seller issues a new one for the new request code (Hub: release old device, issue again).
* A Hub certificate cannot be revoked offline (same documented limit as lifetime `WSS1`): the Hub stops issuing/renewing, and subscriptions simply end.
* If a legacy license is expired/revoked but a valid Hub certificate exists, the Hub certificate applies (renewing through the Hub).

## Build configuration
Public key(s) only, `kid=base64-SPKI`, in `hub-public-keys.txt` or env `WSS_HUB_PUBLIC_KEYS`. **Empty (the default) = Hub certificates are not accepted and the app behaves exactly as before.**
Ship the Hub key only after the Hub is deployed and a test certificate has been issued on a debug build.

## Tests
`license-core/.../HubCertificateTest.kt` uses certificates produced by the real Hub (`license-core/src/test/resources/wss-hub-fixtures.json`, throw-away keys, no production secret).
