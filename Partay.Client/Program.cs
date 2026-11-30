using Microsoft.AspNetCore.Components.Web;
using Microsoft.AspNetCore.Components.WebAssembly.Hosting;
using Partay.Client;
using Partay.Client.Services;

var builder = WebAssemblyHostBuilder.CreateDefault(args);
builder.RootComponents.Add<App>("#app");
builder.RootComponents.Add<HeadOutlet>("head::after");

var appServerUrl = builder.Configuration["AppServerUrl"] ?? "http://localhost:8080/";

builder.Services.AddSingleton<GuestSessionService>();
builder.Services.AddTransient<GuestHeaderHandler>();

builder.Services.AddHttpClient<PartayApiClient>(client =>
    {
        client.BaseAddress = new Uri(appServerUrl);
        client.DefaultRequestHeaders.Add("Accept", "application/json");
    })
    .AddHttpMessageHandler<GuestHeaderHandler>();

await builder.Build().RunAsync();