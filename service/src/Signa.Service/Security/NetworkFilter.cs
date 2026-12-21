using System.Net;
using System.Net.Sockets;

namespace Signa.Service.Security;

/// <summary>
/// Панель — только из локальной сети (ADR-0005 п. 4). Если порт панели всё же пробросили наружу,
/// запросы с публичных адресов получают 403.
/// </summary>
public static class NetworkFilter
{
    public static bool IsLocalNetwork(IPAddress? ip)
    {
        if (ip == null) return false;
        if (ip.IsIPv4MappedToIPv6) ip = ip.MapToIPv4();
        if (IPAddress.IsLoopback(ip)) return true;
        if (ip.AddressFamily == AddressFamily.InterNetwork)
        {
            var b = ip.GetAddressBytes();
            return b[0] == 10
                   || (b[0] == 172 && b[1] >= 16 && b[1] <= 31)
                   || (b[0] == 192 && b[1] == 168)
                   || (b[0] == 169 && b[1] == 254)            // link-local
                   || (b[0] == 100 && b[1] >= 64 && b[1] <= 127); // CGNAT / VPN (Tailscale и т. п.)
        }
        if (ip.AddressFamily == AddressFamily.InterNetworkV6)
        {
            var b = ip.GetAddressBytes();
            return ip.IsIPv6LinkLocal || ip.IsIPv6SiteLocal || (b[0] & 0xFE) == 0xFC; // fc00::/7 ULA
        }
        return false;
    }
}
