using System.Net.WebSockets;
using System.Text;
using System.Text.Json;

namespace Partay.Client.Services;

public sealed record QueueUpdateEvent(string Type, long PartyId, string? JoinCode, string? Reason, long TimestampMs);

/// <summary>
/// Maintains a WebSocket connection from the Blazor server to the App Server (/ws/queue) and
/// notifies subscribed Blazor circuits so they refresh and push UI updates over SignalR.
/// </summary>
public sealed class QueueLiveUpdateService : BackgroundService
{
    private static readonly JsonSerializerOptions Json = new(JsonSerializerDefaults.Web);
    private static readonly TimeSpan ConnectTimeout = TimeSpan.FromSeconds(5);
    private static readonly TimeSpan ReconnectDelay = TimeSpan.FromMilliseconds(500);

    private readonly Uri webSocketUri;
    private readonly ILogger<QueueLiveUpdateService> logger;

    public event Action<QueueUpdateEvent>? OnQueueChanged;

    public QueueLiveUpdateService(IConfiguration configuration, ILogger<QueueLiveUpdateService> logger)
        : this(ResolveWebSocketUri(configuration), logger)
    {
    }

    public QueueLiveUpdateService(Uri webSocketUri, ILogger<QueueLiveUpdateService> logger)
    {
        this.webSocketUri = webSocketUri;
        this.logger = logger;
    }

    public static Uri ResolveWebSocketUri(IConfiguration configuration)
    {
        var explicitUrl = configuration["AppServerWebSocketUrl"];
        if (!string.IsNullOrWhiteSpace(explicitUrl))
        {
            return new Uri(explicitUrl);
        }

        var baseUrl = configuration["AppServerUrl"] ?? "http://localhost:8080/";
        var baseUri = new Uri(baseUrl);
        var builder = new UriBuilder(baseUri)
        {
            Scheme = baseUri.Scheme.Equals("https", StringComparison.OrdinalIgnoreCase) ? "wss" : "ws"
        };
        var basePath = builder.Path.TrimEnd('/');
        builder.Path = $"{basePath}/ws/queue";
        return builder.Uri;
    }

    /// <summary>Parses a WebSocket JSON payload and notifies subscribed Blazor circuits.</summary>
    public bool ProcessMessageJson(string json)
    {
        if (string.IsNullOrWhiteSpace(json))
        {
            return false;
        }
        try
        {
            var update = JsonSerializer.Deserialize<QueueUpdateEvent>(json, Json);
            if (update is null)
            {
                return false;
            }
            OnQueueChanged?.Invoke(update);
            return true;
        }
        catch (JsonException ex)
        {
            logger.LogWarning(ex, "Ignored invalid live-update JSON from App Server: {Payload}", json);
            return false;
        }
    }

    protected override async Task ExecuteAsync(CancellationToken stoppingToken)
    {
        while (!stoppingToken.IsCancellationRequested)
        {
            try
            {
                await ConnectAndListenAsync(stoppingToken);
            }
            catch (OperationCanceledException) when (stoppingToken.IsCancellationRequested)
            {
                break;
            }
            catch (Exception ex)
            {
                logger.LogDebug("Queue WebSocket disconnected from {Uri}: {Message}", webSocketUri, ex.Message);
            }

            try
            {
                await Task.Delay(ReconnectDelay, stoppingToken);
            }
            catch (OperationCanceledException) when (stoppingToken.IsCancellationRequested)
            {
                break;
            }
        }
    }

    private async Task ConnectAndListenAsync(CancellationToken stoppingToken)
    {
        using var socket = new ClientWebSocket();
        using var connectCts = CancellationTokenSource.CreateLinkedTokenSource(stoppingToken);
        connectCts.CancelAfter(ConnectTimeout);

        await socket.ConnectAsync(webSocketUri, connectCts.Token);
        logger.LogInformation("Connected queue live-update WebSocket to {Uri}", webSocketUri);

        var buffer = new byte[4096];
        while (socket.State == WebSocketState.Open && !stoppingToken.IsCancellationRequested)
        {
            using var messageStream = new MemoryStream();
            WebSocketReceiveResult result;
            do
            {
                result = await socket.ReceiveAsync(new ArraySegment<byte>(buffer), stoppingToken);
                if (result.MessageType == WebSocketMessageType.Close)
                {
                    await socket.CloseAsync(WebSocketCloseStatus.NormalClosure, "Closing", CancellationToken.None);
                    return;
                }
                if (result.Count > 0)
                {
                    messageStream.Write(buffer, 0, result.Count);
                }
            } while (!result.EndOfMessage);

            if (result.MessageType == WebSocketMessageType.Text)
            {
                var json = Encoding.UTF8.GetString(messageStream.ToArray());
                ProcessMessageJson(json);
            }
        }
    }
}
