using System.Security.AccessControl;
using System.Security.Principal;

namespace Signa.Service.Security;

/// <summary>
/// Папка секретов (пароль PostgreSQL, ключ сертификата). Права: только SYSTEM, Администраторы и учётная запись службы,
/// без наследования от ProgramData (там по умолчанию читают все пользователи).
/// </summary>
internal static class SecretsDirectory
{
    public static void Ensure(string path)
    {
        if (Directory.Exists(path)) return;
        if (!OperatingSystem.IsWindows())
        {
            Directory.CreateDirectory(path);
            return;
        }
        var sec = new DirectorySecurity();
        sec.SetAccessRuleProtection(isProtected: true, preserveInheritance: false);
        var inherit = InheritanceFlags.ContainerInherit | InheritanceFlags.ObjectInherit;
        foreach (var sid in new[]
                 {
                     new SecurityIdentifier(WellKnownSidType.LocalSystemSid, null),
                     new SecurityIdentifier(WellKnownSidType.BuiltinAdministratorsSid, null),
                     WindowsIdentity.GetCurrent().User!,
                 })
        {
            sec.AddAccessRule(new FileSystemAccessRule(sid, FileSystemRights.FullControl, inherit,
                PropagationFlags.None, AccessControlType.Allow));
        }
        Directory.CreateDirectory(Path.GetDirectoryName(path)!);
        new DirectoryInfo(path).Create(sec);
    }
}
