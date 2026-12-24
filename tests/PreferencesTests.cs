using System.Text.Json;
using Xunit;

namespace HuChuan.Tests;

public sealed class PreferencesTests : IDisposable
{
    private readonly DirectoryInfo _root = Directory.CreateTempSubdirectory("hc-settings-");
    private string PathName => Path.Combine(_root.FullName, "settings.json");

    public void Dispose() => _root.Delete(true);

    private string WriteSettings(string path)
    {
        string original = JsonSerializer.Serialize(new { Folder = _root.FullName, Adapter = "original" });
        File.WriteAllText(path, original);
        return original;
    }

    [Fact]
    public void MissingDirectoryAllowsFirstSaveAndNormalUpdate()
    {
        string path = Path.Combine(_root.FullName, "new", "settings.json");
        var prefs = Preferences.Load(path);
        Assert.False(prefs.SaveBlocked);
        prefs.Folder = _root.FullName;
        prefs.Adapter = "first";
        prefs.Save();
        Assert.Equal("first", Preferences.Load(path).Adapter);
        prefs.Adapter = "second";
        prefs.Save();
        var reloaded = Preferences.Load(path);
        Assert.Equal("second", reloaded.Adapter);
        Assert.Equal(_root.FullName, reloaded.Folder);
    }

    [Fact]
    public void ValidSettingsCanBeUpdatedWithoutLosingOtherValue()
    {
        WriteSettings(PathName);
        var prefs = Preferences.Load(PathName);
        Assert.False(prefs.SaveBlocked);
        prefs.Adapter = "changed";
        prefs.Save();
        var reloaded = Preferences.Load(PathName);
        Assert.Equal(_root.FullName, reloaded.Folder);
        Assert.Equal("changed", reloaded.Adapter);
        Assert.Single(_root.GetFiles());
    }

    [Fact]
    public void ReadSharingFailureDoesNotPermitOverwriteAfterLockIsReleased()
    {
        string original = WriteSettings(PathName);
        Preferences prefs;
        using (File.Open(PathName, FileMode.Open, FileAccess.ReadWrite, FileShare.None))
            prefs = Preferences.Load(PathName);
        Assert.True(prefs.SaveBlocked);
        prefs.Adapter = "changed";
        Assert.Throws<IOException>(prefs.Save);
        Assert.Equal(original, File.ReadAllText(PathName));
        Assert.Single(_root.GetFiles());
        Assert.False(Preferences.Load(PathName).SaveBlocked);
    }

    [Theory]
    [InlineData("{broken")]
    [InlineData("null")]
    [InlineData("{\"Folder\":\"relative\"}")]
    public void InvalidSettingsDoNotPermitOverwrite(string original)
    {
        File.WriteAllText(PathName, original);
        var prefs = Preferences.Load(PathName);
        Assert.True(prefs.SaveBlocked);
        prefs.Adapter = "changed";
        Assert.Throws<IOException>(prefs.Save);
        Assert.Equal(original, File.ReadAllText(PathName));
        Assert.Single(_root.GetFiles());
    }

    [Fact]
    public void FirstRunDoesNotReplaceFileCreatedAfterLoad()
    {
        var prefs = Preferences.Load(PathName);
        Assert.False(prefs.SaveBlocked);
        string original = WriteSettings(PathName);
        prefs.Adapter = "changed";
        Assert.Throws<IOException>(prefs.Save);
        Assert.Equal(original, File.ReadAllText(PathName));
        Assert.Single(_root.GetFiles());
    }
}
