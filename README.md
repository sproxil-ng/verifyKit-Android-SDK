# VerifyKit for Android

VerifyKit lets an Android app check whether a product is genuine. Your app gives the
SDK the code printed on the product (typed, or read by a scanner), the SDK asks the
Sproxil verification service, and you get back a clear verdict to show the user.

It works from both **Kotlin** and **Java**.

## Contents

- [Requirements](#requirements)
- [Installation](#installation)
- [Quick start](#quick-start)
- [Creating the client](#creating-the-client)
- [Verifying a code](#verifying-a-code)
- [Reading the result](#reading-the-result)
- [Handling errors](#handling-errors)
- [Built-in scanner (optional)](#built-in-scanner-optional)
- [Configuration](#configuration)
- [Threading](#threading)
- [Your API keys](#your-api-keys)
- [Sample app](#sample-app)
- [Troubleshooting](#troubleshooting)
- [API at a glance](#api-at-a-glance)

## Requirements

| | |
|---|---|
| Android version | 5.0 (API 21) or later |
| Language | Kotlin or Java 8+ |
| API keys | A development key and a production key, issued to you by Sproxil |
| Permissions | `INTERNET`, added to your app automatically by the SDK |
| Built-in scanner only | A device with Google Play services |

## Installation

VerifyKit comes as two libraries. Every app needs the first; the second is only for
apps that want the ready-made scanner screen.

| Library | What it does | Needed? |
|---|---|---|
| `com.sproxil:verifykit` | Sends a code for verification and returns the verdict | Always |
| `com.sproxil:verifykit-scanner` | Opens a barcode and QR scanner screen with one call | Optional |

Add them to your app module's build file.

**Kotlin DSL (`build.gradle.kts`)**

```kotlin
dependencies {
    implementation("com.sproxil:verifykit:0.2.0")

    // Only if you want the built-in scanner screen:
    implementation("com.sproxil:verifykit-scanner:0.2.0")
}
```

**Groovy (`build.gradle`)**

```groovy
dependencies {
    implementation 'com.sproxil:verifykit:0.2.0'

    // Only if you want the built-in scanner screen:
    implementation 'com.sproxil:verifykit-scanner:0.2.0'
}
```

Use the same version number for both libraries.

## Quick start

**Kotlin**

```kotlin
val verifyKit = VerifyKit.create(context, "YOUR_API_KEY")

lifecycleScope.launch {
    try {
        val result = verifyKit.verify("ABC123456789")
        if (result.isGenuine) {
            showGenuine(result.message)
        } else {
            showNotGenuine(result.status, result.message)
        }
    } catch (e: VerifyKitException) {
        showError(e.message)
    }
}
```

**Java**

```java
VerifyKit verifyKit = VerifyKit.create(context, "YOUR_API_KEY");

verifyKit.verify("ABC123456789", new VerifyCallback() {
    @Override
    public void onSuccess(VerificationResult result) {
        if (result.isGenuine()) {
            showGenuine(result.getMessage());
        } else {
            showNotGenuine(result.getStatus(), result.getMessage());
        }
    }

    @Override
    public void onError(VerifyKitException error) {
        showError(error.getMessage());
    }
});
```

## Creating the client

`VerifyKit` is the entry point. Create **one** instance and reuse it for every
verification; it is safe to share across screens and threads.

Create it with a `Context` and your API key.

**Kotlin**

```kotlin
val verifyKit = VerifyKit.create(context, "YOUR_API_KEY")
```

**Java**

```java
VerifyKit verifyKit = VerifyKit.create(context, "YOUR_API_KEY");
```

Any `Context` will do; the SDK keeps only the application context. Use your
development key in debug builds and your production key in release builds, as shown
in [Your API keys](#your-api-keys).

A common place to keep the client is your `Application` class:

```kotlin
class MyApp : Application() {
    val verifyKit: VerifyKit by lazy { VerifyKit.create(this, BuildConfig.VERIFYKIT_API_KEY) }
}
```

`create` throws `IllegalArgumentException` if the API key is blank. To change
timeouts or other settings, use the builder described in
[Configuration](#configuration).

## Verifying a code

There are three ways to verify, depending on how your app is written. All three send
the same request and return the same result.

| Method | Use it when | Runs on |
|---|---|---|
| `suspend fun verify(code)` | Kotlin with coroutines | Any thread, including main |
| `verify(code, callback)` | Java, or Kotlin without coroutines | Any thread, including main |
| `verifyBlocking(code)` | You are already on a background thread | Background threads only |

Spaces around the code are removed for you. A blank code throws
`IllegalArgumentException`, so check for empty input before calling.

### Kotlin coroutines

```kotlin
class VerifyViewModel(private val verifyKit: VerifyKit) : ViewModel() {

    fun verify(code: String) {
        viewModelScope.launch {
            try {
                val result = verifyKit.verify(code)
                // update your UI state with result
            } catch (e: VerifyKitException) {
                // update your UI state with the error
            }
        }
    }
}
```

Cancelling the coroutine (for example when the screen closes) cancels the request.

### Callback (Java and Kotlin)

```java
Cancellable request = verifyKit.verify(code, new VerifyCallback() {
    @Override
    public void onSuccess(VerificationResult result) {
        // show the verdict
    }

    @Override
    public void onError(VerifyKitException error) {
        // show the error
    }
});
```

Exactly one of the two methods is called, on the main thread, so you can update
views directly. Keep the returned `Cancellable` and cancel it when the screen goes
away; after `cancel()` the callback is not called.

```java
@Override
protected void onDestroy() {
    super.onDestroy();
    if (request != null) request.cancel();
}
```

### Blocking

```java
// On a background thread, e.g. inside an Executor or WorkManager worker
try {
    VerificationResult result = verifyKit.verifyBlocking(code);
} catch (VerifyKitException e) {
    // no verdict could be obtained
}
```

Do not call `verifyBlocking` on the main thread. Android does not allow network
calls there and the app will crash.

## Reading the result

Every completed verification gives you a `VerificationResult`.

| Property | Kotlin | Java | Meaning |
|---|---|---|---|
| Code | `result.code` | `result.getCode()` | The code that was verified |
| Status | `result.status` | `result.getStatus()` | The verdict, one of the values below |
| Message | `result.message` | `result.getMessage()` | Text from the verification service that you can show to the user. May be `null` and may span several lines |
| Genuine? | `result.isGenuine` | `result.isGenuine()` | `true` only when the status is `GENUINE` |

### Statuses

| `VerificationStatus` | Meaning | Suggested action in your app |
|---|---|---|
| `GENUINE` | The product is authentic | Show a clear success screen |
| `FAKE` | The code belongs to a counterfeit product | Warn the user not to use the product |
| `USED` | The code is real but was verified before | Warn the user; a reused code can mean a copied label |
| `INVALID_CODE` | The code is not recognised, usually mistyped or misread | Ask the user to check the code and try again |
| `UNKNOWN` | The service could not identify the code, or returned a status newer than this SDK version | Show the message and suggest trying again later |

Always handle `UNKNOWN`. It keeps your app working if new statuses are introduced
in the future.

**Kotlin**

```kotlin
when (result.status) {
    VerificationStatus.GENUINE -> showGenuine(result.message)
    VerificationStatus.FAKE -> showFake(result.message)
    VerificationStatus.USED -> showUsed(result.message)
    VerificationStatus.INVALID_CODE -> askToCheckCode(result.message)
    VerificationStatus.UNKNOWN -> showUnknown(result.message)
}
```

**Java**

```java
switch (result.getStatus()) {
    case GENUINE:
        showGenuine(result.getMessage());
        break;
    case FAKE:
        showFake(result.getMessage());
        break;
    case USED:
        showUsed(result.getMessage());
        break;
    case INVALID_CODE:
        askToCheckCode(result.getMessage());
        break;
    case UNKNOWN:
    default:
        showUnknown(result.getMessage());
        break;
}
```

## Handling errors

A fake, used, invalid or unknown code is **not** an error; it arrives as a normal
`VerificationResult`. A `VerifyKitException` means the SDK could not get a verdict
at all.

| Exception | When it happens | What to do |
|---|---|---|
| `VerifyKitException.Network` | No internet, the request timed out, or the service could not be reached | Tell the user the check could not be completed and to check their connection |
| `VerifyKitException.Unauthorized` | The API key is missing, wrong or revoked, or this app is not allowed to use the service | Check the key you passed to `VerifyKit.create`. See [Troubleshooting](#troubleshooting) |
| `VerifyKitException.DeviceNotSupported` | The client was created without an API key, using `VerifyKit.create(context)`, and this device cannot be used that way | Create the client with your API key: `VerifyKit.create(context, apiKey)` |
| `VerifyKitException.RateLimited` | Too many requests in a short time | Ask the user to wait. `retryAfterSeconds` says how long, when known |
| `VerifyKitException.Server` | The service reported a problem | Tell the user the service is unavailable. `httpCode` and `serverMessage` carry the details |
| `VerifyKitException.InvalidResponse` | The reply could not be understood | Tell the user the check could not be completed; if it persists, update to the latest SDK version |

Every exception has a readable `message`. `Unauthorized`, `RateLimited` and `Server`
also expose `serverMessage`, the text returned by the service, which may be `null`.

### Do not retry automatically

The SDK sends each verification exactly once and never retries on its own. Your app
must not retry automatically either: no retry loops, no "try again" in the
background, no re-sending when the connection comes back.

When a call fails, show the error and stop. A request that failed after it was sent
may already have reached the service, so sending the same code again can count as a
second check of it. Leave the decision to check again to the user.

**Kotlin**

```kotlin
try {
    val result = verifyKit.verify(code)
    show(result)
} catch (e: VerifyKitException) {
    when (e) {
        is VerifyKitException.Network -> showMessage("Check your internet connection and try again.")
        is VerifyKitException.Unauthorized -> showMessage("This app is not authorised to verify products.")
        is VerifyKitException.DeviceNotSupported -> showMessage("This device cannot verify products.")
        is VerifyKitException.RateLimited -> showMessage("Too many attempts. Please wait a moment.")
        is VerifyKitException.Server -> showMessage("The service is unavailable. Please try again later.")
        is VerifyKitException.InvalidResponse -> showMessage("Something went wrong. Please try again.")
    }
}
```

**Java**

```java
@Override
public void onError(VerifyKitException error) {
    if (error instanceof VerifyKitException.Network) {
        showMessage("Check your internet connection and try again.");
    } else if (error instanceof VerifyKitException.Unauthorized) {
        showMessage("This app is not authorised to verify products.");
    } else if (error instanceof VerifyKitException.DeviceNotSupported) {
        showMessage("This device cannot verify products.");
    } else if (error instanceof VerifyKitException.RateLimited) {
        Long wait = ((VerifyKitException.RateLimited) error).getRetryAfterSeconds();
        showMessage("Too many attempts. Please wait a moment.");
    } else if (error instanceof VerifyKitException.Server) {
        showMessage("The service is unavailable. Please try again later.");
    } else {
        showMessage("Something went wrong. Please try again.");
    }
}
```

## Built-in scanner (optional)

If your app does not already have a scanner, the `verifykit-scanner` library opens
one for you. It reads QR codes and all common barcode formats.

- The scanner screen is provided by Google Play services, so your app needs **no
  camera permission** and no camera code.
- It does not work on devices without Google Play services. On those devices, let
  the user type the code and call `verifyKit.verify(code)`.

### Scan and verify in one call

**Kotlin**

```kotlin
lifecycleScope.launch {
    try {
        val result = VerifyKitScanner.scanAndVerify(this@MainActivity, verifyKit)
        if (result == null) {
            // the user closed the scanner without scanning
        } else {
            show(result)
        }
    } catch (e: ScannerException) {
        // the scanner could not be opened
    } catch (e: VerifyKitException) {
        // the code was scanned but no verdict could be obtained
    }
}
```

**Java**

```java
VerifyKitScanner.scanAndVerify(this, verifyKit, new ScanVerifyCallback() {
    @Override
    public void onSuccess(VerificationResult result) {
        // show the verdict
    }

    @Override
    public void onError(VerifyKitException error) {
        // the code was scanned but no verdict could be obtained
    }

    @Override
    public void onScanCancelled() {
        // the user closed the scanner without scanning
    }

    @Override
    public void onScanFailed(ScannerException error) {
        // the scanner could not be opened
    }
});
```

### Scan only

Use this when you want the scanned text first, for example to show it to the user
before verifying.

**Kotlin**

```kotlin
val code: String? = VerifyKitScanner.scan(context)   // null if the user cancelled
```

**Java**

```java
VerifyKitScanner.scan(this, new ScanCallback() {
    @Override
    public void onCodeScanned(String code) { }

    @Override
    public void onScanCancelled() { }

    @Override
    public void onScanFailed(ScannerException error) { }
});
```

### Using your own scanner

You do not need `verifykit-scanner` at all. Read the code with any scanner library
and pass the text to `verifyKit.verify(code)`.

## Configuration

`VerifyKit.create(...)` uses sensible defaults. Use the builder to change them.

**Kotlin**

```kotlin
val verifyKit = VerifyKit.Builder(context)
    .apiKey("YOUR_API_KEY")
    .timeoutSeconds(30)
    .build()
```

**Java**

```java
VerifyKit verifyKit = new VerifyKit.Builder(context)
        .apiKey("YOUR_API_KEY")
        .timeoutSeconds(30)
        .build();
```

| Option | Default | Purpose |
|---|---|---|
| `apiKey(String)` | None | Your API key |
| `timeoutSeconds(long)` | 20 | How long to wait for a verification before failing with `Network`. The service answers within 15 seconds, so keep this above 15 |
| `callbackExecutor(Executor)` | Main thread | Where `VerifyCallback` methods are called |
| `baseUrl(String)` | Sproxil production service | Use a different service address. Only set this if Sproxil gave you one, for example for testing |

## Threading

- `suspend fun verify(code)` and `verify(code, callback)` do their network work in
  the background. Call them from anywhere, including the main thread.
- Callback methods run on the main thread unless you set `callbackExecutor`.
- `verifyBlocking(code)` blocks the calling thread until the verdict arrives. Use
  it only from a background thread.
- Scanner callbacks run on the main thread.

## Your API keys

Sproxil issues you two keys.

| Key | Use it in |
|---|---|
| Development key (`vk_dev_…`) | Debug and test builds |
| Production key (`vk_prod_…`) | The signed release build you publish |

Do not ship the development key in a release build. It is meant for a small number
of test phones and has a lower request limit.

- Do not commit them to source control. Keep them in a file that git ignores, such
  as `local.properties`, and read them at build time.
- Keys are shown to you once. Store them somewhere safe; if you lose one, ask
  Sproxil for a replacement.
- Any key shipped inside an app can be extracted by someone who has the app, so
  treat it as an identifier rather than a secret. If you believe a key is being
  misused, ask Sproxil to replace it.

One way to give each build type its own key without committing either:

```properties
# local.properties (not committed)
verifykit.devApiKey=your-development-key
verifykit.prodApiKey=your-production-key
```

```kotlin
// app/build.gradle.kts
import java.util.Properties

val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use(::load)
}

fun apiKeyField(property: String) = "\"${localProperties.getProperty(property, "").trim()}\""

android {
    buildTypes {
        debug {
            buildConfigField("String", "VERIFYKIT_API_KEY", apiKeyField("verifykit.devApiKey"))
        }
        release {
            buildConfigField("String", "VERIFYKIT_API_KEY", apiKeyField("verifykit.prodApiKey"))
        }
    }
    buildFeatures {
        buildConfig = true
    }
}
```

```kotlin
val verifyKit = VerifyKit.create(context, BuildConfig.VERIFYKIT_API_KEY)
```

## Sample app

The `sample` folder in this repository is a small working app that uses both
libraries: a field to type a code, a **Verify typed code** button and a **Scan and
verify** button.

To run it:

1. Open the project in Android Studio.
2. Add your development key to `local.properties` in the project folder:

   ```properties
   verifykit.apiKey=your-development-key
   verifykit.deviceKeys=true
   ```

3. Choose **sample** in the run configuration list and press **Run**.

The whole integration is in
[MainActivity.kt](sample/src/main/kotlin/com/sproxil/verifykit/sample/MainActivity.kt).

## Troubleshooting

| Problem | Likely cause and fix |
|---|---|
| Gradle reports it could not find `com.sproxil:verifykit` | Make sure `mavenCentral()` is listed in the `repositories` block of your `settings.gradle` file, and that the version number is correct |
| Every call fails with `Unauthorized` | The API key is wrong, has extra characters, or was not included in the build. Log whether the key is empty (not the key itself) to check |
| `Unauthorized` saying the app is not registered or the build is not approved | The key is mistyped, or the key does not match the build: use the development key in debug builds and the production key in release builds. If both are right, contact Sproxil |
| `DeviceNotSupported` | The client was created with `VerifyKit.create(context)`. Pass your API key: `VerifyKit.create(context, apiKey)` |
| Every call fails with `Network` | The device has no internet access, or a firewall or VPN is blocking the request |
| The app crashes with `NetworkOnMainThreadException` | `verifyBlocking` was called on the main thread. Use `verify` instead |
| `IllegalArgumentException: code must not be blank` | An empty code was passed. Check the input before calling `verify` |
| The scanner does not open, or `onScanFailed` is called | The device has no Google Play services, or it is out of date. Let the user type the code instead |
| A genuine product shows `USED` | The code was verified before. This is the expected result for a second check of the same code |

## API at a glance

**`com.sproxil.verifykit`**

| Type | Purpose |
|---|---|
| `VerifyKit` | The client. `create(context, apiKey)`, `Builder`, `verify`, `verifyBlocking` |
| `VerificationResult` | The verdict: `code`, `status`, `message`, `isGenuine` |
| `VerificationStatus` | `GENUINE`, `FAKE`, `USED`, `INVALID_CODE`, `UNKNOWN` |
| `VerifyCallback` | `onSuccess(result)` and `onError(error)` for the callback style |
| `Cancellable` | Returned by the callback style; `cancel()` and `isCancelled` |
| `VerifyKitException` | `Network`, `Unauthorized`, `DeviceNotSupported`, `RateLimited`, `Server`, `InvalidResponse` |

**`com.sproxil.verifykit.scanner`** (optional library)

| Type | Purpose |
|---|---|
| `VerifyKitScanner` | `scan(...)` and `scanAndVerify(...)` |
| `ScanCallback` | `onCodeScanned`, `onScanCancelled`, `onScanFailed` |
| `ScanVerifyCallback` | `VerifyCallback` plus `onScanCancelled` and `onScanFailed` |
| `ScannerException` | The scanner could not be opened or could not read the code |

Every class and method also carries documentation that Android Studio shows when
you hover over it or use autocomplete.
