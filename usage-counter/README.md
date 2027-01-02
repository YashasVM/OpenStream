# User count

OpenStream can count how many people use it without knowing who they are. The totals are public at <https://openstream-count.yash0.in/>.

**It is off until you say yes.** The phone app and the OBS dock each ask once, after you have streamed. Saying no, or closing the question on the phone, keeps it off. You can change your mind in the app's Settings or at the bottom of the OpenStream dock.

## What is sent

On days you start a stream, one message like this:

```json
{"app":"obs","version":"1.7.0","os":"windows","first":["day","week"]}
```

| Field | Values |
| :--- | :--- |
| `app` | `obs` or `android` |
| `version` | The OpenStream version |
| `os` | `windows`, `linux` or `android` |
| `first` | Which totals go up by 1: `day`, `week`, `month`, `ever` |

There is no ID. Your own device remembers the date it was last counted, so it can tell that a stream is the first one this week. The server refuses messages with any other field.

Video, sound, names, device models, camera names, network details and stream keys are never sent.

## Your IP address

Every internet request carries one. Cloudflare hosts the counter and sees it to deliver the message. The counter uses it for about a minute to limit spam. It does not save it, and request logs are off.

## What is stored

Totals per day, week and month, split by app, version and system. See [schema.sql](schema.sql). There is no row per person, so there is nothing to look up or delete for one person.

The numbers are a guide, not proof. People who say no are missing, someone using a phone with OBS can appear once in each app, and a determined person could send false messages.

## Run it

Needs Node.js 22.13 or later.

```sh
cd usage-counter
node --test
npx wrangler@4 d1 execute openstream-count --local --file schema.sql
npx wrangler@4 dev
```

Publish a change. This needs `npx wrangler@4 login` once:

```sh
npx wrangler@4 deploy
```

To run your own copy, change the account, database and address in `wrangler.jsonc`, then create the database with `npx wrangler@4 d1 create openstream-count` and load `schema.sql` with `--remote` instead of `--local`. The apps' address is set in `user-count.cpp` and `UserCount.kt`.
