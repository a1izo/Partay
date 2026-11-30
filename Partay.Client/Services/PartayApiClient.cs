namespace Partay.Client.Services;

public class PartayApiClient(HttpClient http)
{
    public async Task<(bool IsHealthy, string StatusMessage)> CheckHealthAsync()
    {
        try
        {
            var response = await http.GetAsync("api/health");
            return response.IsSuccessStatusCode
                ? (true, "Connected to App Server (200 OK)")
                : (false, $"App Server responded with {(int)response.StatusCode}");
        }
        catch (Exception ex)
        {
            return (false, $"Connection failed: {ex.Message}");
        }
    }
}