namespace Partay.Client.Services;

public class GuestHeaderHandler(GuestSessionService session) : DelegatingHandler
{
    protected override Task<HttpResponseMessage> SendAsync(
        HttpRequestMessage request,
        CancellationToken cancellationToken)
    {
        if (!string.IsNullOrWhiteSpace(session.GuestId))
        {
            request.Headers.Remove("X-Guest-Id");
            request.Headers.Add("X-Guest-Id", session.GuestId);
        }

        return base.SendAsync(request, cancellationToken);
    }
}