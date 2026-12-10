using Partay.Client;
using Partay.Client.Services;

var builder = WebApplication.CreateBuilder(args);

builder.Services.AddRazorComponents()
    .AddInteractiveServerComponents();

// Server to server: the Blazor server calls the App Server. Use localhost here.
var appServerUrl = builder.Configuration["AppServerUrl"] ?? "http://localhost:8080/";

// Scoped = one per user circuit. A singleton would share one guest or host between every phone.
builder.Services.AddScoped<GuestSessionService>();
builder.Services.AddScoped<HostSessionService>();
// Shared WebSocket client from Blazor server to App Server; pushes updates into each SignalR circuit.
builder.Services.AddSingleton<QueueLiveUpdateService>();
builder.Services.AddHostedService(sp => sp.GetRequiredService<QueueLiveUpdateService>());
builder.Services.AddHttpClient<PartayApiClient>(client =>
{
    client.BaseAddress = new Uri(appServerUrl);
    client.DefaultRequestHeaders.Add("Accept", "application/json");
});
builder.Services.Configure<PartayOptions>(builder.Configuration.GetSection("Partay"));

var app = builder.Build();

if (!app.Environment.IsDevelopment())
{
    app.UseExceptionHandler("/not-found", createScopeForErrors: true);
}

app.UseStatusCodePagesWithReExecute("/not-found");
app.UseAntiforgery();

app.MapStaticAssets();
app.MapRazorComponents<App>()
    .AddInteractiveServerRenderMode();

app.Run();
