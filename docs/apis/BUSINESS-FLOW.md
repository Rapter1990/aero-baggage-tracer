# Business flow with the Postman collection

The steps of each service in the order of the collection `postman/AeroTrace.postman_collection.json`.
For set-up, see [Postman collection](API.md#postman-collection).

## Overview

```text
Accounts → Check-in → Scans → Risk → Recovery case → Capacity → Notification → Search and reports
```

- Run a service folder top to bottom. Later requests use IDs and tokens saved by earlier ones.
- Delay between requests: about 3000 ms for Identity (sign-in rate limit), 500 ms for the others.
- Identity creates its own accounts. The other services sign in with the dev accounts of the
  environment file.

## Contents

1. [Identity Service](#1-identity-service)
2. [Journey Service](#2-journey-service)
3. [Recovery Service](#3-recovery-service)
4. [Capacity Service](#4-capacity-service)
5. [Search Service](#5-search-service)
6. [Notification Service](#6-notification-service)
7. [End to end: risk to resolution](#7-end-to-end-risk-to-resolution)
8. [Not covered by the collection](#not-covered-by-the-collection)

## 1. Identity Service

| Step | Role | Requests | Action |
|---|---|---|---|
| 1 | No token | 1.1.1–1.1.2 | Register a passenger |
| 2 | Admin | 1.2.1–1.2.3 | Register an agent, a dispatcher and an administrator |
| 3 | No token | 1.3.1–1.3.4 | Refused: weak password, empty fields, invalid email, unknown role |
| 4 | No token | 1.3.5–1.3.6 | Duplicate username or email is answered like a new one |
| 5 | No token, passenger | 1.3.7–1.3.8 | Staff registration refused |
| 6 | Passenger | 2.1.1–2.1.2 | Log in with the username, then the email |
| 7 | Agent, dispatcher, admin | 2.2.1–2.2.4 | Log in the new staff and the configured administrator |
| 8 | Passenger, unknown user | 2.3.1–2.3.3 | Refused: wrong password, unknown user, empty fields |
| 9 | Passenger | 3.1 | Refresh the token (rotation) |
| 10 | Passenger | 3.2–3.6 | Refused: used, unknown, missing or wrong kind of token |
| 11 | Passenger | 4.1 | Forgot password |
| 12 | No token | 4.2–4.3 | Unknown account, empty body |
| 13 | Passenger | 5.1 | Weak new password refused |
| 14 | Passenger | 5.2 | Reset the password |
| 15 | Passenger | 5.3–5.6 | Refused: used or unknown reset token, old refresh token, old password |
| 16 | Passenger | 5.7 | Log in with the new password |
| 17 | Passenger | 6.1–6.2 | Log out, and log out again |
| 18 | Passenger | 6.3–6.4 | Refresh after logout refused; unknown token still answers 200 |
| 19 | No token | 7.1 | A path that is not exposed is refused |
| 20 | No token | 8.1–8.2 | Health and login directly on the service |
| 21 | No token | 9.1–9.4 | Email verification: resend, and refused calls |

## 2. Journey Service

Request numbers start again in each role folder.

| Step | Role | Requests | Action |
|---|---|---|---|
| 1 | Agent | 1.1 | Sign in |
| 2 | Agent | 2.1 | Register a bag |
| 3 | Agent | 2.2–2.5 | Refused: duplicate tag, invalid tag, short connection, no token |
| 4 | Agent | 3.1 | Barcode scan (check-in) |
| 5 | Agent | 3.2–3.3 | Same key again (same answer); same key for another scan (refused) |
| 6 | Agent | 3.4–3.5 | RFID scan (sorting), conveyor scan (loaded) |
| 7 | Agent | 3.6 | Late scan is flagged, state unchanged |
| 8 | Agent | 3.7–3.9 | Refused: no key, unknown bag, no token |
| 9 | Agent | 4.1–4.3 | Read the journey, then two refusals |
| 10 | Passenger | 1.1, 2.1–2.2, 3.1 | Sign in, staff calls refused, read own journey |
| 11 | Other passenger | 1.1, 2.1 | Sign in, cannot see that bag (404) |
| 12 | No token | 1.1, 2.1 (Service checks) | Health and OpenAPI definition |

## 3. Recovery Service

| Step | Role | Requests | Action |
|---|---|---|---|
| 1 | Agent, dispatcher, admin, passenger | 1.1–1.4 | Sign in |
| 2 | Agent | 2.1–2.2 | Open a case; the repeated request returns the same case |
| 3 | Agent | 2.3–2.4 | Refused: same bag and leg again, invalid bag tag |
| 4 | Dispatcher | 3.1–3.2 | Move to ASSESSING; the repeated move changes nothing |
| 5 | Dispatcher | 3.3–3.6 | Refused: old version, skipped state, no reason, unknown case |
| 6 | Dispatcher | 4.1 | Assign the case to the agent |
| 7 | Agent, dispatcher, admin | 4.2–4.4 | Same assignee changes nothing; bad assignee and admin refused |
| 8 | Admin | 5.1 | Provide capacity for the flight leg |
| 9 | Dispatcher | 5.2 | Move to RESERVED (holds a slot) |
| 10 | Agent | 5.3–5.5 | See the held slot, cancel the case, the slot is back |
| 11 | Dispatcher, agent | 5.6–5.7 | A closed case cannot be moved or assigned |
| 12 | Agent | 5.8 | Open a new case for the same bag and leg |
| 13 | Dispatcher, agent | 6.1–6.3 | List cases, size cap, unknown state refused |
| 14 | Agent | 7.1–7.2 | Read the policy; changing it is refused |
| 15 | Admin | 7.3–7.6 | Change the policy, two refusals, put it back |
| 16 | No token, passenger, admin | 8.1–8.5 | Refused calls |
| 17 | No token | 9.1–9.2 | Health and OpenAPI definition |

## 4. Capacity Service

| Step | Role | Requests | Action |
|---|---|---|---|
| 1 | Admin, agent, dispatcher, passenger | 1.1–1.4 | Sign in |
| 2 | Admin, agent | 2.1–2.3 | Create a resource with 3 slots, read it, set the same total |
| 3 | Agent, admin | 2.4–2.7 | Refused: agent sets total, invalid id, out of range, unknown resource |
| 4 | Agent | 2.8 | List the resources |
| 5 | Agent | 3.1–3.3 | Hold a slot; the repeat takes nothing more |
| 6 | Agent | 3.4–3.9 | Second hold and refusals: reused id or key, full, no resource, zero slots |
| 7 | Passenger, no token | 3.10–3.11 | Holding refused |
| 8 | Dispatcher | 4.1–4.4 | Confirm and release the first hold, each repeated safely |
| 9 | Agent, dispatcher | 4.5–4.10 | Released holds stay released; unknown holds refused |
| 10 | Dispatcher, agent | 4.11–4.12 | Release the second hold; all 3 slots are free |
| 11 | Passenger, dispatcher, no token, admin | 5.1–5.4 | Refused calls |
| 12 | Agent | 6.1 | Hold a slot through the gateway |
| 13 | Service token | 6.2–6.3 | Confirm and release without a user token |
| 14 | Agent | 6.4 | All 3 slots are free; the audit shows the service |
| 15 | Service token | 6.5–6.7 | Refused: hold, wrong token, through the gateway |
| 16 | No token | 7.1–7.2 | Health and OpenAPI definition |

## 5. Search Service

| Step | Role | Requests | Action |
|---|---|---|---|
| 1 | Admin, dispatcher, agent, passenger | 1.1–1.4 | Sign in |
| 2 | Agent | 2.1–2.3 | First page, next page, combined filters |
| 3 | Agent | 2.4–2.5 | Refused: size over 100, forged cursor |
| 4 | Dispatcher | 3.1–3.2 | Airport report; wrong time range refused |
| 5 | Dispatcher | 4.1 | Indexing lag and indexes |
| 6 | Agent | 4.2 | Index status refused |
| 7 | Admin | 5.1–5.3 | Start a rebuild, repeat with the same key, read the job |
| 8 | Dispatcher | 5.4 | Rebuild refused |
| 9 | Passenger, no token | 6.1–6.3 | Refused calls |

## 6. Notification Service

| Step | Role | Requests | Action |
|---|---|---|---|
| 1 | Agent, dispatcher, admin, passenger | 1.1–1.4 | Sign in |
| 2 | Agent | 2.1 | Open a case (no handler, so no notification) |
| 3 | Dispatcher | 2.2 | Move to ASSESSING (still no handler) |
| 4 | Dispatcher | 2.3 | Assign the case to the agent (notifies the agent) |
| 5 | Agent | 3.1–3.4 | List, read and page the notification |
| 6 | Dispatcher, admin, passenger | 4.1–4.4 | Nobody else can see it |
| 7 | Agent | 4.5 | An unknown id answers 404 |
| 8 | No token | 5.1–5.2 | Refused without a token |
| 9 | Agent | 5.3–5.6 | Refused: wrong size, wrong page, invalid id |
| 10 | No token | 6.1–6.2 | Health and OpenAPI definition |

## 7. End to end: risk to resolution

Folder `End to end - risk to resolution`. Run it with the Collection Runner: step 3.1 repeats itself
until the case exists.

| Step | Role | Requests | Action |
|---|---|---|---|
| 1 | Agent, dispatcher, admin | 1.1–1.3 | Sign in |
| 2 | Agent | 2.1 | Register a bag whose first flight leaves in 12 minutes |
| 3 | Agent | 2.2 | Check-in scan: the bag is not loaded, so the leg is high risk |
| 4 | Agent | 3.1 | Wait until the system has opened the case |
| 5 | Dispatcher | 4.1–4.2 | Move to ASSESSING and assign the agent |
| 6 | Admin | 4.3 | Provide capacity for the flight leg |
| 7 | Dispatcher | 4.4–4.5 | Move to RESERVED, then IN_TRANSIT |
| 8 | Agent | 4.6 | Move to RESOLVED |
| 9 | Dispatcher | 4.7 | A resolved case cannot be reopened |
| 10 | Agent, dispatcher | 5.1–5.2 | Open a case for the second leg and close it as unrecoverable |

## Not covered by the collection

| Part | Why |
|---|---|
| A successful email verification | The token is sent by mail, and the dev stack has verification off |
| Internal export endpoints | Used between services only; the gateway does not expose them |
