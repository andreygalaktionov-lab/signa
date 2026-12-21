using System.Text;
using Signa.Service;

// Служба Windows (sc.exe create Signa binPath= "...\Signa.Service.exe") или консоль разработчика (dotnet run).
if (Environment.UserInteractive) Console.OutputEncoding = Encoding.UTF8;
var app = SignaApp.Build(args);
await app.RunAsync();
