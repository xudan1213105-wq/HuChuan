using System.ComponentModel;
using System.Diagnostics;
using System.Net.NetworkInformation;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using Microsoft.Win32;
using QRCoder;
using Forms = System.Windows.Forms;

namespace HuChuan;

public partial class MainWindow : Window
{
    private readonly Preferences _prefs;
    private readonly TransferSession _session;
    private readonly TransferServer _server;
    private readonly DispatcherTimer _timer = new() { Interval = TimeSpan.FromMilliseconds(350) };
    private readonly Forms.NotifyIcon _tray;
    private readonly SemaphoreSlim _networkLock = new(1, 1);
    private LanAddress? _lan;
    private string _qrKey = "", _lastIncoming = "", _lastComplete = "";
    private bool _stopping, _closed, _switching, _exitRequested, _trayHintShown;
    private DateTime _toastUntil, _networkCheck;
    private readonly System.Collections.ObjectModel.ObservableCollection<Row> _rows = [];
    private static readonly Brush Green = new SolidColorBrush(Color.FromRgb(19, 167, 123));
    private static readonly Brush Orange = new SolidColorBrush(Color.FromRgb(210, 146, 35));

    public MainWindow()
    {
        InitializeComponent();
        Rows.ItemsSource = _rows;
        Pictures.ItemsSource = _pictures;
        Draft.CommandBindings.Add(new CommandBinding(ApplicationCommands.Paste,
            (_, e) => { e.Handled = true; PasteClipboard(); },
            (_, e) => { e.CanExecute = true; e.Handled = true; }));
        _prefs = App.LocalTest ? new Preferences { Folder = System.IO.Path.Combine(AppContext.BaseDirectory, "test-inbox") } : Preferences.Load();
        if (App.LocalTest)
        {
            Settings.IsEnabled = false;
            LoginReceive.IsEnabled = false;
            ExitButton.Visibility = Visibility.Visible;
            VersionLabel.Visibility = Visibility.Collapsed;
            AppHeading.Text = "仅本机测试 · 手机不可连";
            AppHeading.Foreground = Brushes.Firebrick;
            AppHeading.FontSize = 16;
        }
        _session = new(() => _prefs.Folder, trustPath: App.LocalTest ? null : System.IO.Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),"HuChuan","phone.dat"));
        _server = new(_session);
        Draft.TextChanged += (_, _) => TrackDraft();
        _tray = new Forms.NotifyIcon { Icon = System.Drawing.Icon.ExtractAssociatedIcon(Environment.ProcessPath!), Text = "互传", ContextMenuStrip = new Forms.ContextMenuStrip() };
        _tray.ContextMenuStrip.Items.Add("打开互传", null, (_, _) => Restore());
        _tray.ContextMenuStrip.Items.Add("打开接收文件夹", null, (_, _) => Reveal(_prefs.Folder));
        _tray.ContextMenuStrip.Items.Add("退出互传（停止接收）", null, (_, _) => ExitApplication());
        _tray.DoubleClick += (_, _) => Restore();
        _tray.BalloonTipClicked += (_, _) => { Restore(); Draft.Focus(); };
        _timer.Tick += (_, _) => Render();
        StateChanged += (_, _) => ((Grid)Content).Margin = WindowState == WindowState.Maximized ? new Thickness(8) : new Thickness(0);
    }

    internal void Start(bool background)
    {
        if (background)
        {
            // Create the native handle for hotkeys without showing or activating the window.
            new System.Windows.Interop.WindowInteropHelper(this).EnsureHandle();
            _tray.Visible = true;
        }
        else Show();
        if (!App.LocalTest) RefreshLoginStartup();
        ShowFolder.ToolTip = _prefs.Folder;
        SetupShortcuts();
        _timer.Start();
        NetworkChange.NetworkAddressChanged += OnNetworkChange;
        _ = StartNetwork();
        if (!background && _prefs.SaveBlocked) Notify("设置读取失败，暂用默认设置；已保护原文件");
    }

    private static bool StartupError(Exception e) =>
        e is IOException or UnauthorizedAccessException or System.Security.SecurityException;

    private void RefreshLoginStartup()
    {
        try { LoginReceive.IsChecked = LoginStartup.Enabled; }
        catch (Exception ex) when (StartupError(ex))
        {
            LoginReceive.IsEnabled = false;
            LoginReceive.ToolTip = "无法读取当前用户的 Windows 启动项";
        }
    }

    private void ChangeLoginStartup(object sender, RoutedEventArgs e)
    {
        if (App.LocalTest) return;
        bool enabled = LoginReceive.IsChecked == true;
        try
        {
            LoginStartup.Enabled = enabled;
            if (LoginStartup.Enabled != enabled) throw new IOException();
            Notify(enabled ? "登录 Windows 后会在托盘接收文件" : "已关闭登录自启，本次仍可后台接收");
        }
        catch (Exception ex) when (StartupError(ex))
        {
            LoginReceive.IsChecked = !enabled;
            RefreshLoginStartup();
            Notify("无法更新 Windows 启动项，请检查系统权限和程序路径");
        }
    }

    private void OnNetworkChange(object? sender, EventArgs e) => Dispatcher.InvokeAsync(() => _networkCheck = DateTime.UtcNow.AddSeconds(2));

    private async Task StartNetwork(LanAddress? choice = null, bool explicitRefresh = false)
    {
        await _networkLock.WaitAsync();
        try
        {
            if (_stopping) return;
            _switching = true;
            Network.IsEnabled = Retry.IsEnabled = false;
            var available = App.LocalTest
                ? new List<LanAddress> { new("本机测试", System.Net.IPAddress.Loopback, 8) }
                : await Task.Run(LanAddress.Detect);
            var lan = choice ?? available.FirstOrDefault(a => a.Adapter == _prefs.Adapter) ?? available.FirstOrDefault();
            if (lan == _lan && _server.Url != "")
            {
                if (explicitRefresh) Notify("网络正常 · " + _lan!.Label);
                return;
            }
            if (choice != null && _session.View().Peer != null && !Confirm("切换网卡会断开当前设备并清空待发送列表，继续吗？")) return;
            PairPanel.Visibility = Connected.Visibility = Visibility.Collapsed;
            Unavailable.Visibility = Visibility.Visible;
            Problem.Text = "正在连接局域网…";
            _lan = null;
            await _server.DisposeAsync();
            if (lan == null)
            {
                Problem.Text = "未找到可用的局域网地址。\n请连接 Wi-Fi 或插好网线后重试。";
                return;
            }
            if (_stopping) return;
            await _server.StartAsync(lan, App.LocalTest ? 0 : 52879);
            _lan = lan;
            _qrKey = "";
            if (choice != null) { _prefs.Adapter = choice.Adapter; SavePreferences(); }
        }
        catch (Exception ex)
        {
            _lan = null;
            Problem.Text = "无法启动局域网服务，请重试或更换网卡。\n" + ex.GetBaseException().Message;
            await _server.DisposeAsync();
        }
        finally
        {
            _networkLock.Release();
            _switching = false;
            // At logon Windows can finish configuring the adapter after we start.
            if (!_stopping && _lan == null && _networkCheck == default)
                _networkCheck = DateTime.UtcNow.AddSeconds(15);
            Network.IsEnabled = !App.LocalTest;
            Retry.IsEnabled = true;
            if (!_stopping) Render();
        }
    }

    private void ChooseNetwork(object sender, RoutedEventArgs e)
    {
        var menu = new ContextMenu { PlacementTarget = Network, Placement = System.Windows.Controls.Primitives.PlacementMode.Top };
        foreach (var a in LanAddress.Detect())
        {
            var item = new MenuItem { Header = a.Label, IsChecked = a == _lan };
            item.Click += async (_, _) => await StartNetwork(a);
            menu.Items.Add(item);
        }
        if (menu.Items.Count > 0) menu.Items.Add(new Separator());
        var refresh = new MenuItem { Header = "重新检测网络" };
        refresh.Click += RefreshNetwork;
        menu.Items.Add(refresh);
        menu.IsOpen = true;
    }

    private async void RefreshNetwork(object sender, RoutedEventArgs e) => await StartNetwork(explicitRefresh: true);
    private void Render()
    {
        if (_stopping || _switching) return;
        RefreshNotes();
        var now = DateTime.UtcNow;
        if (_networkCheck != default && now >= _networkCheck)
        {
            _networkCheck = default;
            _ = StartNetwork();
            return;
        }
        if (now > _toastUntil) ToastBox.Visibility = Visibility.Collapsed;
        var view = _session.View();
        bool ready = _lan != null, paired = view.Peer != null;
        ForgetButton.Visibility = _session.Remembered ? Visibility.Visible : Visibility.Collapsed;
        PairTitle.Text = _session.Paused ? "自动连接已暂停" : _session.Remembered ? "等待已配对手机" : "用手机扫码连接";
        PairHelp.Text = ready && !App.LocalTest && !_server.Discoverable ? "广播不可用，可用上次地址或扫码" : _session.Paused ? "点击下方恢复自动连接" : _session.Remembered ? "打开安卓互传即可自动重连" : "请将手机和电脑连到同一局域网";
        ResumeButton.Visibility = _session.Paused ? Visibility.Visible : Visibility.Collapsed;
        NewCode.Visibility = _session.Paused ? Visibility.Collapsed : Visibility.Visible;
        Disconnect.Content = _session.Remembered ? "断开并暂停自动连接" : "断开连接";
        Status.Text = !ready ? "网络不可用" : !paired ? "等待连接" : view.Present ? "设备已连接" : "等待手机返回";
        Light.Fill = ready && paired && view.Present ? Green : Orange;
        NetworkText.Text = _lan?.Label ?? "未连接";
        Unavailable.Visibility = ready ? Visibility.Collapsed : Visibility.Visible;
        PairPanel.Visibility = ready && !paired ? Visibility.Visible : Visibility.Collapsed;
        Connected.Visibility = ready && paired ? Visibility.Visible : Visibility.Collapsed;
        if (ready && !paired && _qrKey != view.Key)
        {
            _qrKey = view.Key;
            Address.Content = _server.Url;
            PairCode.Text = view.Pin.Insert(3, " ");
            using var data = QRCodeGenerator.GenerateQrCode(_server.Url + "/#" + view.Key, QRCodeGenerator.ECCLevel.M);
            using var qr = new PngByteQRCode(data);
            using var stream = new MemoryStream(qr.GetGraphic(8, [22, 36, 65], [255, 255, 255]));
            var bitmap = new BitmapImage();
            bitmap.BeginInit(); bitmap.StreamSource = stream; bitmap.CacheOption = BitmapCacheOption.OnLoad; bitmap.EndInit();
            bitmap.Freeze();
            Qr.Source = bitmap;
        }
        if (paired)
        {
            DeviceLight.Fill = view.Present ? Green : Orange;
            DeviceCheck.Visibility = view.Present ? Visibility.Visible : Visibility.Collapsed;
            DeviceClock.Visibility = view.Present ? Visibility.Collapsed : Visibility.Visible;
            DeviceTitle.Text = view.Present ? "已连接设备" : "等待手机返回";
            Peer.Text = view.Peer;
            PeerHint.Text = view.Present ? "安卓 App 打开时自动接收文件，\n浏览器需点击下载。" : _session.Remembered ? "打开手机互传即可重连。\n若已更换手机，请先断开。" : "本次连接未保存配对。\n请先断开，再用新版安卓 App 配对。";
        }
        var (sent, received) = _session.Lists();
        if (received.Length > 0 && _lastIncoming != received[0].Id)
        {
            _lastIncoming = received[0].Id;
            ReceivedTab.IsChecked = true;
            if (_rows.Count > 0) Rows.ScrollIntoView(_rows[0]);
        }
        if (received.FirstOrDefault(x => x.State == "已接收") is { } done && done.Id != _lastComplete)
        {
            _lastComplete = done.Id;
            if (!IsVisible) _tray.ShowBalloonTip(3000, "已收到文件", done.Name, Forms.ToolTipIcon.Info);
        }
        SentTab.Content = "发给手机" + (sent.Length > 0 ? $"  {sent.Length}" : "");
        ReceivedTab.Content = "来自手机" + (received.Length > 0 ? $"  {received.Length}" : "");
        bool sending = SentTab.IsChecked == true;
        var manual = sent.Where(x => x.State == "待确认").Select(x => x.Id).ToArray();
        DropHint.Text = view.Present ? "松手即发送，支持多选和 Ctrl+V 粘贴" :
            view.DropBinding != null ? (_session.Paused ? "已暂停，恢复后仅自动发给原手机" : "拖入后，原手机重连时自动发送") :
            paired ? "拖入后，当前浏览器返回即可下载" :
            view.FirstPairingBinding != null ? "拖入后自动发给下一台配对设备" :
            "自动连接已暂停，请先恢复连接";
        SendPending.Visibility = sending && manual.Length != 0 ? Visibility.Visible : Visibility.Collapsed;
        SendPending.Content = view.Present ? "确认发送" : "连接即发送";
        SendPending.ToolTip = view.CanSendPendingDirectly ? "发送待确认文件，原手机会自动接收" :
            view.Present ? "核对设备后发送待确认文件" :
            view.DropBinding != null ? "仅在原手机重连后发送待确认文件" :
            paired ? "当前设备返回后即可下载待确认文件" : "下一台成功配对的手机或浏览器将收到本批待确认文件";
        _pendingAction = (view, manual);
        var list = sending ? sent : received;
        Empty.Visibility = list.Length == 0 ? Visibility.Visible : Visibility.Collapsed;
        Clear.Visibility = list.Length == 0 ? Visibility.Collapsed : Visibility.Visible;
        Clear.Content = sending ? "清空列表" : "清空记录";
        Clear.ToolTip = sending ? "撤回未传输的分享并清除发送记录，保留源文件" : "只清除接收记录，保留已保存的文件";
        EmptyText.Text = !sending ? "手机发来的文件会显示在这里" :
            view.Present ? "安卓 App 自动接收，浏览器需点击下载" : "暂无待发文件";
        // Preserve selection, mouse capture and decoded thumbnails during progress updates.
        if (!_dragging) SyncRows(list);
    }

    private sealed class Row(TransferView item) : INotifyPropertyChanged
    {
        public TransferView Item => item;
        public bool Available => State == "已接收";
        public bool Picture => Available && ReceivedFiles.IsPicture(Path);
        public Cursor Pointer => Available ? Cursors.Hand : Cursors.Arrow;
        public Visibility CopyVisibility => Available ? Visibility.Visible : Visibility.Collapsed;
        public string CopyHint => Picture ? "复制图片，可直接粘贴" : "复制原文件";
        public string Hint => Name + (Available ? "\n拖到其他应用 · Ctrl / Shift 多选 · 右键更多操作" :
            State == "待原手机" ? "\n仅在原手机重连后自动发送，点移除可取消" :
            State == "待连接" ? "\n下一台配对设备连接后自动发送，点移除可取消" : "");
        public BitmapSource? Thumbnail { get; private set; }
        public event PropertyChangedEventHandler? PropertyChanged;
        public async Task LoadThumbnail()
        {
            Thumbnail = await ReceivedFiles.Decode(Path, 160);
            PropertyChanged?.Invoke(this, new(nameof(Thumbnail)));
        }
        public string Id => item.Id;
        public string Name => item.Name;
        public string State => item.State;
        public string Path => item.Path;
        public string Badge { get { string ext = System.IO.Path.GetExtension(Name).TrimStart('.'); return ext.Length is > 0 and <= 5 && ext.All(char.IsAsciiLetterOrDigit) ? ext.ToUpperInvariant() : "文件"; } }
        private bool Active => State is "发送中" or "接收中";
        public string Detail => Active ? $"{Format(item.Done)} / {Format(item.Size)}  ·  {Percent:0}%" : Format(item.Size) + (Picture ? "  ·  点图预览，拖出原图" : Available ? "  ·  可拖出" : "");
        public double Percent => item.Size == 0 ? 0 : (double)item.Done * 100 / item.Size;
        public Visibility Bar => Active ? Visibility.Visible : Visibility.Collapsed;
        public string Tint => State is "已接收" or "已发出" or "手机已保存" ? "#118065" : Active || State == "待下载" ? "#596A88" : "#AA4E20";
        public string Action => Active ? "取消" : State == "已接收" ? "定位" : "移除";
        private static string Format(long bytes)
        {
            string[] units = ["B", "KB", "MB", "GB", "TB"];
            double n = bytes;
            int i = 0;
            while (n >= 1024 && i < units.Length - 1) { n /= 1024; i++; }
            return $"{n:0.#} {units[i]}";
        }
    }

    private void RowAction(object sender, RoutedEventArgs e)
    {
        if (((Button)sender).DataContext is not Row row) return;
        if (row.Action == "定位") Reveal(row.Path, true);
        else _session.Remove(row.Id);
        Render();
    }
    private void ClearList(object sender, RoutedEventArgs e)
    {
        _session.Clear(SentTab.IsChecked == true);
        Notify("已清除非传输中的记录，磁盘文件不受影响");
        Render();
    }
    private void SwitchList(object sender, RoutedEventArgs e)
    {
        if (!IsLoaded) return;
        Render();
        if (_rows.Count != 0) Rows.ScrollIntoView(_rows[0]);
    }
    private void PickFiles(object sender, RoutedEventArgs e)
    {
        var target = _session.View();
        var dialog = new OpenFileDialog { Multiselect = true, Title = "选择要发给手机的文件", CheckFileExists = true, DereferenceLinks = false };
        if (dialog.ShowDialog(this) == true) AddFiles(dialog.FileNames, target);
    }
    private void DropClick(object sender, MouseButtonEventArgs e)
    {
        if (!e.Handled && !Pick.IsMouseOver) PickFiles(sender, e);
    }
    private SessionView? _dropTarget;
    private void OnDrag(object sender, DragEventArgs e)
    {
        bool ok = !_dragging && e.Data.GetDataPresent(DataFormats.FileDrop);
        e.Effects = ok ? DragDropEffects.Copy : DragDropEffects.None;
        if (ok)
        {
            _dropTarget ??= _session.View();
            DropArea.Background = new SolidColorBrush(Color.FromRgb(216, 230, 255));
        }
        e.Handled = true;
    }
    private void OnDragLeave(object sender, DragEventArgs e)
    {
        _dropTarget = null;
        DropArea.Background = new SolidColorBrush(Color.FromRgb(237,243,255));
    }
    private void OnDrop(object sender, DragEventArgs e)
    {
        var target = _dropTarget ?? _session.View();
        OnDragLeave(sender, e);
        if (_dragging) { e.Effects = DragDropEffects.None; e.Handled = true; return; }
        if (e.Data.GetData(DataFormats.FileDrop) is string[] files) { e.Handled=true; AddFiles(files, target, directSend: true); }
    }
    private void OnKey(object sender, KeyEventArgs e)
    {
        if (e.Key == Key.O && Keyboard.Modifiers == ModifierKeys.Control) { e.Handled = true; if (!e.IsRepeat) PickFiles(sender, e); return; }
        if (e.Key == Key.Enter && Keyboard.Modifiers == ModifierKeys.Control) { e.Handled = true; if (!e.IsRepeat && SendText.IsEnabled) SendNote(sender,e); return; }
        if (e.Key == Key.V && Keyboard.Modifiers == ModifierKeys.Control)
        {
            e.Handled = true;
            if (!e.IsRepeat) PasteClipboard();
        }
    }
    internal void FromExplorer(string[] files)
    {
        var target = _session.View();
        bool quiet = files.Length > 0 && !IsActive && (target.Peer != null || target.TrustedPhoneBinding != null);
        if (!quiet) Restore();
        // Both a new Explorer launch and a file forwarded to the tray are explicit sends.
        if (files.Length > 0) AddFiles(files, target, quiet, directSend: true);
    }

    private void AddFiles(IEnumerable<string> paths, SessionView target, bool quiet = false, bool directSend = false)
    {
        int added, skipped;
        int status = directSend ? _session.AddDrop(paths, target, out added, out skipped)
            : _session.AddBatch(paths, target.Target, out added, out skipped, keepPending: true,
                intendedPhone: target.TrustedPhoneBinding);
        SentTab.IsChecked = true;
        Render();
        if (_rows.Count != 0) Rows.ScrollIntoView(_rows[^1]);
        if (status == 202 && added > 0)
        {
            string when = target.FirstPairingBinding != null ? "下一台设备配对后" :
                _session.Paused ? "恢复自动连接并等原手机重连后" : "原手机重连后";
            Feedback($"{when}自动发送 {added} 个文件" + (skipped > 0 ? $"，跳过 {skipped} 个" : ""));
        }
        else if (status != 204 && added > 0)
        {
            string reason = directSend || target.Peer != null ? "连接已更换" : "尚未指定设备";
            string action = _session.View().Present ? "请核对设备后确认发送" : "可点「连接即发送」";
            Feedback($"{reason}，{added} 个文件待确认，{action}" + (skipped > 0 ? $"，跳过 {skipped} 个" : ""));
        }
        else if (quiet) Feedback($"已加入 {added} 个文件，跳过 {skipped} 个");
        else if (skipped > 0) Notify($"已添加 {added} 个，跳过 {skipped} 个重复或不支持的项目。仅支持本地文件，最多 500 个。");
    }

    private (SessionView Target, string[] Ids)? _pendingAction;
    private void ConfirmPending(object sender, RoutedEventArgs e)
    {
        if (_pendingAction is not { } action || action.Ids.Length == 0) return;
        var (target, ids) = action;
        bool success;
        string message;
        if (!target.Present)
        {
            success = _session.SendWhenConnected(target, ids);
            string who = target.DropBinding != null ? "原手机" : target.Peer == null ? "下一台配对设备" : "当前设备";
            message = $"{who}连接后发送 {ids.Length} 个文件，移除可取消";
        }
        else
        {
            if (!target.CanSendPendingDirectly &&
                !ConfirmDestination($"将列表中 {ids.Length} 个待确认文件发送到 {target.Peer}？")) return;
            success = _session.PublishPending(target.Key, ids, requireBoundPhone: target.CanSendPendingDirectly) == 204;
            message = $"已加入发送列表，共 {ids.Length} 个文件";
        }
        Render();
        Notify(success ? message : "连接或文件列表已更换，未发送，请重新确认");
    }

    private bool ConfirmDestination(string text) =>
        MessageBox.Show(this, text, "确认接收设备", MessageBoxButton.YesNo,
            MessageBoxImage.Question, MessageBoxResult.No) == MessageBoxResult.Yes;
    private void CopyUrl(object sender, RoutedEventArgs e)
    {
        try { Clipboard.SetText(_server.Url); Notify("已复制网址，打开后需输入配对码"); }
        catch (System.Runtime.InteropServices.ExternalException) { Notify("无法访问剪贴板"); }
    }
    private void ResumeDevice(object sender,RoutedEventArgs e){_session.Pause(false);Render();}
    private void ForgetDevice(object sender,RoutedEventArgs e){
        if(!Confirm("忘记已配对手机？该手机的连接和传输将停止，下次需重新配对。"))return;
        try{_session.Forget();Render();}catch(Exception ex) when(ex is IOException or UnauthorizedAccessException){Notify("无法删除配对记录");}
    }
    private void Renew(object sender, RoutedEventArgs e)
    {
        if (_session.View().Active != 0 && !Confirm("断开连接会中止传输并清空待发送列表，确定继续吗？")) return;
        if(sender==Disconnect && _session.Remembered)_session.Pause(true);else _session.Reset(cancelDrops: true);
        Render();
    }
    private void ChooseFolder(object sender, RoutedEventArgs e)
    {
        var dialog = new OpenFolderDialog { Title = "更改接收文件夹", InitialDirectory = Directory.Exists(_prefs.Folder) ? _prefs.Folder : Environment.GetFolderPath(Environment.SpecialFolder.UserProfile) };
        if (dialog.ShowDialog(this) != true) return;
        if (dialog.FolderName.StartsWith(@"\\") || new DriveInfo(Path.GetPathRoot(dialog.FolderName)!).DriveType == DriveType.Network) { Notify("请选择本机目录"); return; }
        _prefs.Folder = dialog.FolderName;
        ShowFolder.ToolTip = _prefs.Folder;
        if (SavePreferences()) Notify("新文件将保存到：" + _prefs.Folder);
    }
    private bool SavePreferences()
    {
        if (_prefs.SaveBlocked)
        {
            Notify("设置读取失败，原文件未被覆盖；修改仅本次有效，请检查原设置后重启");
            return false;
        }
        try { _prefs.Save(); return true; }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { Notify("设置保存失败，本次运行仍然有效"); return false; }
    }
    private void OpenFolder(object sender, RoutedEventArgs e) => Reveal(_prefs.Folder);
    private void Reveal(string path, bool select = false)
    {
        try
        {
            if (select && !File.Exists(path)) { Notify("文件已被移动或删除"); return; }
            if (!select) Directory.CreateDirectory(path);
            Process.Start(new ProcessStartInfo(System.IO.Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Windows), "explorer.exe"), (select ? "/select," : "") + $"\"{path}\"") { UseShellExecute = false });
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or Win32Exception or ArgumentException) { Notify("无法打开接收目录，请更改保存位置"); }
    }
    private void Notify(string message)
    {
        ToastBox.Visibility = Visibility.Visible;
        ToastText.Text = message;
        _toastUntil = DateTime.UtcNow.AddSeconds(3);
    }
    private bool Confirm(string text) => MessageBox.Show(this, text, "互传", MessageBoxButton.YesNo, MessageBoxImage.Question) == MessageBoxResult.Yes;
    public void Restore()
    {
        if (_stopping) return;
        if (!App.LocalTest) RefreshLoginStartup();
        Show(); WindowState = WindowState.Normal; Activate();
        _tray.Visible = false;
        if (_prefs.SaveBlocked) Notify("设置读取失败，已保护原文件；修改仅本次有效");
    }
    private void Tray(object sender, RoutedEventArgs e) => HideToTray();
    private void HideToTray()
    {
        _tray.Visible = true;
        Hide();
        if (!_trayHintShown && !App.LocalTest)
        {
            _trayHintShown = true;
            _tray.ShowBalloonTip(3000, "互传已收至托盘", "仍可收发文件。双击图标打开，右键可退出。", Forms.ToolTipIcon.Info);
        }
    }
    private void Minimize(object sender, RoutedEventArgs e) => WindowState = WindowState.Minimized;
    private void ExitTest(object sender, RoutedEventArgs e) { if (App.LocalTest) ExitApplication(); }
    internal void ExitApplication()
    {
        if (_stopping) return;
        if (!App.LocalTest && !CanHandOff)
        {
            Restore();
            if (!Confirm("退出将停止接收，中止正在进行的传输，并丢弃待发文件列表和草稿。确定退出吗？")) return;
        }
        _exitRequested = true;
        Close();
    }
    // Called on the dispatcher. A background launcher must not discard a local draft.
    internal bool CanHandOff => !_stopping && IsEnabled && _quick == null && !_encodingPicture &&
        _pictures.Count == 0 && string.IsNullOrWhiteSpace(Draft.Text) && _session.View().Active == 0 &&
        !_session.Lists().Sent.Any(x => x.State is "待确认" or "待原手机" or "待连接" or "待下载");

    private async void OnClosing(object? sender, CancelEventArgs e)
    {
        if (_closed) return;
        e.Cancel = true;
        if (_stopping) return;
        if (!_exitRequested) { HideToTray(); return; }
        _exitRequested = false;
        _stopping = true;
        StopShortcuts();
        _timer.Stop();
        NetworkChange.NetworkAddressChanged -= OnNetworkChange;
        Hide();
        _tray.Dispose();
        await Task.Yield();
        await _networkLock.WaitAsync();
        try { await _server.DisposeAsync(); }
        finally { _networkLock.Release(); _closed = true; Close(); }
    }
}
