using Xunit;

namespace HuChuan.Tests;

public sealed class InstanceHandoffTests
{
    [Fact]
    public void LogonOnlyStartsHiddenWithoutFilesAndCannotReplaceAnInstance()
    {
        Assert.True(InstanceHandoff.BackgroundLaunch(["--background"]));
        Assert.True(InstanceHandoff.BackgroundLaunch(["--local-test", "--background"]));
        Assert.False(InstanceHandoff.ExplicitLaunch(["--background"]));
        Assert.False(InstanceHandoff.BackgroundLaunch([]));
        Assert.False(InstanceHandoff.BackgroundLaunch(["--background", @"C:\work\sample.txt"]));
        Assert.Equal("\"D:\\互传 app\\HuChuan.exe\" --background", LoginStartup.Command(@"D:\互传 app\HuChuan.exe"));
    }

    [Fact]
    public void OpeningTrayVersionRestoresOwnerEvenWithWorkInProgress()
    {
        var version = new Version(1, 7, 0, 0);
        Assert.Equal(InstanceHandoff.Route.Forward, InstanceHandoff.Choose(true, version, version));
        Assert.Equal(InstanceHandoff.Route.RequestClose, InstanceHandoff.Choose(true, new Version(1, 6, 3, 0), version));
        Assert.Equal(InstanceHandoff.Route.Decline, InstanceHandoff.Choose(true, version, new Version(1, 6, 3, 0)));
    }

    [Fact]
    public void OnlyExplicitLaunchMayRequestReplacement()
    {
        Assert.True(InstanceHandoff.ExplicitLaunch([]));
        Assert.True(InstanceHandoff.ExplicitLaunch(["--local-test"]));
        Assert.False(InstanceHandoff.ExplicitLaunch(["--local-test", "note.txt"]));
        Assert.False(InstanceHandoff.ExplicitLaunch([@"C:\Test\note.txt"]));
        Assert.False(InstanceHandoff.ExplicitLaunch(["--other"]));
    }

    [Fact]
    public void FilesAreForwardedEvenWhenTheInstalledVersionDiffers()
    {
        var current = new Version(1, 6, 3, 0);
        foreach (var running in new[] { new Version(1, 6, 2, 0), current, new Version(1, 6, 4, 0) })
            Assert.Equal(InstanceHandoff.Route.Forward, InstanceHandoff.Choose(false, running, current));
    }

    [Theory]
    [InlineData(0)]
    [InlineData(1)]
    [InlineData(2)]
    public void OnlySupportedLegacyBuildsUseTheWindowRoute(int build)
    {
        Assert.Equal(InstanceHandoff.Route.LegacyClose,
            InstanceHandoff.Choose(true, new Version(1, 6, build, 0), new Version(1, 6, 3, 0)));
    }

    [Fact]
    public void CooperativeHandoffNeverDowngradesOrReplacesUnknownLegacyVersions()
    {
        var current = new Version(1, 6, 3, 0);
        var next = new Version(1, 6, 4, 0);
        Assert.Equal(InstanceHandoff.Route.RequestClose, InstanceHandoff.Choose(true, current, current));
        Assert.Equal(InstanceHandoff.Route.RequestClose, InstanceHandoff.Choose(true, current, next));
        Assert.Equal(InstanceHandoff.Route.Decline, InstanceHandoff.Choose(true, next, current));
        Assert.Equal(InstanceHandoff.Route.Decline, InstanceHandoff.Choose(true, new Version(1, 5, 0, 0), next));
    }

    [Fact]
    public void PeerRequiresProductIdentityAndTheSameWindowsSession()
    {
        Assert.True(InstanceHandoff.IsOurApp("互传", "HuChuan.dll", 1, 1));
        Assert.False(InstanceHandoff.IsOurApp("互传", "HuChuan.dll", 1, 2));
        Assert.False(InstanceHandoff.IsOurApp("互传", "Other.dll", 1, 1));
        Assert.False(InstanceHandoff.IsOurApp("Other", "HuChuan.dll", 1, 1));
        Assert.False(InstanceHandoff.IsOurApp(null, null, 1, 1));
    }
}
