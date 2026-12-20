# DekhBhaal

Poultry shed charging monitor and caretaker alerting app built with Kotlin, Jetpack Compose, Firebase Cloud Messaging, and AWS serverless services.

## Overview

DekhBhaal (*"looking after"*) runs as one Android app in two roles (English and Hindi):

- **Shed phone:** Stays in the shed on its wall charger, monitors charging in the background (5-second debounce), saves events offline in Room, and stays completely silent.
- **Caretaker phone:** Joins with a one-time 6-digit pairing code, receives FCM push alerts, and plays a repeating alarm until **Acknowledge** is tapped.

Because a loose cable, adapter fault, or switched socket looks the same as a grid outage, alerts always report a **possible power interruption**.

## Stack

- **Android (`android/`):** Kotlin `2.2.20`, Jetpack Compose (Material 3), Room `2.7.2`, DataStore `1.1.7`, WorkManager `2.10.1`, Retrofit `2.11.0`, OkHttp `4.12.0`, Android Keystore, Firebase Cloud Messaging (`firebase-bom 34.4.0`).
- **Backend (`backend/`):** TypeScript `5.7.3`, Node.js `22.x` (`arm64`), AWS SAM (`backend/template.yaml`) with Amazon API Gateway (HTTP API), 4 AWS Lambda functions (`AuthorizerFunction`, `ApiFunction`, `NotifierFunction`, `AlertTickFunction`), 12 Amazon DynamoDB tables + Incidents DynamoDB Stream, Amazon EventBridge Scheduler, AWS SSM Parameter Store (`SecureString` Firebase service-account key), 2 Amazon SQS DLQs, IAM roles, and CloudWatch Logs.

## Quick Start

### Configuration
- Copy [`.env.example`](.env.example) if setting local environment overrides (never commit secrets).
- Android Firebase config goes in `android/app/google-services.json` (git-ignored). Without it, debug builds compile but receive no FCM push notifications.
- Backend deploy config goes in `backend/samconfig.toml` based on [`backend/samconfig.toml.example`](backend/samconfig.toml.example) (git-ignored).

### Android Tests, Lint & Build
```bash
cd android
./gradlew testDebugUnitTest lintDebug assembleDebug
```
*(Use `.\gradlew.bat` on Windows PowerShell.)*

### Backend Typecheck, Tests & SAM Validation
Start DynamoDB Local on port `8000` (for example from `backend/.dynamodb-local/`), then run:
```bash
cd backend
npm ci
npm run typecheck
npm test
sam validate --region ap-southeast-2
```

### Deployed Smoke Check
```powershell
.\scripts\smoke.ps1 -Profile YOUR_PROFILE -StackName dekhbhaal-dev
```
