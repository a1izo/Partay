# Partay

Partay is a shared playlist for parties, built as our third semester project (SEP3) at VIA University College. The host signs in with Spotify and starts a party, and the guests join from their phones with a six letter code or a QR code. Everyone can search Spotify, add songs to the queue and like the songs they want to hear next, and the queue reorders itself by likes. Partay keeps the host's Spotify playlist in the same order, so the music follows what the room wants without one person holding the phone all night.

The project is made by Alex Turcanu, Ilja Zaicevs, Kristína Sopková and Rodrigo Sardinha.

## How it is built

The system has three tiers that talk to each other over the network.

- The client (`Partay.Client`) is a Blazor Web App in C#. It renders the pages on the server and keeps a live connection to each phone.
- The App Server (`app-server`) is a Java Spring Boot application that holds all the business rules. The client calls it over REST, it calls Spotify for search, login and the playlist, and it pushes live queue updates to the client over a WebSocket.
- The Data Server (`data-server`) is a Java Spring Boot application that stores and reads the data in MySQL. The App Server talks to it over gRPC, and the shared contract is in `proto/src/main/proto/partay_data.proto`. Likes are also kept in Redis when it is running.

## Running it locally

You need JDK 21 or newer, the .NET 10 SDK, PowerShell 7 and MySQL 8.4, either through Docker or as a portable install. The script `scripts/setup-check.ps1` checks what you have and offers to install what is missing on Windows. On macOS, install the same tools with Homebrew (`brew install openjdk@21 powershell mysql@8.4` and the .NET 10 SDK from Microsoft), or run MySQL in Docker Desktop.

Before the first run, create a Spotify app at https://developer.spotify.com/dashboard with the redirect URI `http://127.0.0.1:8080/api/auth/callback`. Then copy `.env.example` to `.env` and fill in the Client ID and Client Secret. The account that owns the app needs Spotify Premium. Without these settings the App Server falls back to a small set of built-in songs, so you can still try the app offline.

Build the two Java servers once, and again after every pull:

```
pwsh scripts/build.ps1
```

Then start the parts in this order, each in its own terminal:

```
pwsh scripts/run-db.ps1     # MySQL (and Redis if Docker is available)
pwsh scripts/run-t3.ps1     # Data Server on port 9090
pwsh scripts/run-t2.ps1     # App Server on port 8080
cd Partay.Client
dotnet run                  # the client on http://localhost:5247
```

Open http://localhost:5247, choose "Host with Spotify" and start a party. If you want to join from your phone, run the client with the `phone` launch profile in Rider (or `dotnet run --launch-profile phone`) and make sure the phone is on the same Wi-Fi as your computer. The QR code on the host screen then points to your computer's network address, so the phone can open it directly.

When a change adds a new column to the database, drop the Partay tables once (or run `docker compose down -v`) and restart the Data Server so it creates them again.

## Tests

Running `./mvnw test` from the repository root runs the Java tests for both servers. The Data Server integration tests use Testcontainers and skip themselves when Docker is not running. The client smoke tests run with `dotnet run --project Partay.Client/Tests`.

There is also a load test that sends 50 simulated guests to a running App Server at the same time. With the database, the Data Server and the App Server running, start it with `java scripts/load-test/LoadTest.java http://localhost:8080 50`. The results from our last run are in `docs/testing/sprint-4-results.md`.

## API

While the App Server is running, every endpoint is listed and can be tried out in Swagger at http://localhost:8080/swagger-ui.html. Guests identify themselves with the `X-Guest-Id` header and the host with the `X-Host-Session` header, both of which the client sends for you.

## More documentation

Meeting notes are in `docs/meetings`, and test results are in `docs/testing`. The designs for every screen are in the team's Figma file, and the backlog and sprint tracking live on the team tracker.
