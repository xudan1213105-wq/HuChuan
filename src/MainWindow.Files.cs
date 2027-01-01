using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace HuChuan;

public partial class MainWindow
{
    private bool _dragging;
    private Point _start;
    private FrameworkElement? _pressed;
    private Row? _anchor;
    private readonly ImageCopyGuard _imageCopies = new();

    private void SyncRows(TransferView[] files)
    {
        if (_rows.Count == files.Length && _rows.Select(r => r.Item).SequenceEqual(files)) return;
        var ids = files.Select(f => f.Id).ToHashSet();
        for (int i = _rows.Count - 1; i >= 0; i--)
            if (!ids.Contains(_rows[i].Id)) _rows.RemoveAt(i);
        // A promoted drop can move ahead of an older manual draft. Move its row
        // rather than inserting a second row with the same ID.
        for (int i = 0; i < files.Length; i++)
        {
            if (i < _rows.Count && _rows[i].Id != files[i].Id &&
                _rows.FirstOrDefault(r => r.Id == files[i].Id) is { } existing)
                _rows.Move(_rows.IndexOf(existing), i);
            if (i < _rows.Count && _rows[i].Item == files[i]) continue;
            var row = new Row(files[i]);
            if (i < _rows.Count && _rows[i].Id == row.Id) _rows[i] = row;
            else _rows.Insert(i, row);
            if (row.Picture) _ = row.LoadThumbnail();
        }
        if (_anchor != null && !_rows.Contains(_anchor)) _anchor = null;
    }

    private Row[] Selection() => Rows.SelectedItems.Cast<Row>().Where(r => r.Available).OrderBy(r => _rows.IndexOf(r)).ToArray();

    private void FileDown(object sender, MouseButtonEventArgs e)
    {
        if (sender is not FrameworkElement { DataContext: Row { Available: true } row } surface) return;
        e.Handled = true;
        Rows.Focus();
        bool ctrl = Keyboard.Modifiers.HasFlag(ModifierKeys.Control);
        if (Keyboard.Modifiers.HasFlag(ModifierKeys.Shift) && _anchor != null)
        {
            int start = _rows.IndexOf(_anchor), end = _rows.IndexOf(row);
            if (!ctrl) Rows.UnselectAll();
            for (int i = Math.Min(start, end); i <= Math.Max(start, end); i++)
                if (_rows[i].Available && !Rows.SelectedItems.Contains(_rows[i])) Rows.SelectedItems.Add(_rows[i]);
            return;
        }
        _anchor = row;
        if (ctrl)
        {
            if (Rows.SelectedItems.Contains(row)) Rows.SelectedItems.Remove(row);
            else Rows.SelectedItems.Add(row);
            return;
        }
        if (!Rows.SelectedItems.Contains(row)) Rows.SelectedItem = row;
        _start = e.GetPosition(this);
        if (surface.CaptureMouse()) _pressed = surface;
    }

    private void FileUp(object sender, MouseButtonEventArgs e)
    {
        if (sender is not FrameworkElement surface || _pressed != surface || !surface.IsMouseCaptured) return;
        _pressed = null;
        surface.ReleaseMouseCapture();
        e.Handled = true;
        if (!surface.IsMouseOver || surface.DataContext is not Row row) return;
        if (Rows.SelectedItems.Count > 1) { Rows.SelectedItem = row; return; }
        if (row.Picture) Preview(row);
    }

    private void FileMove(object sender, MouseEventArgs e)
    {
        if (sender is not FrameworkElement surface || surface != _pressed || !surface.IsMouseCaptured) return;
        Vector delta = e.GetPosition(this) - _start;
        if (e.LeftButton == MouseButtonState.Pressed && Math.Abs(delta.X) < SystemParameters.MinimumHorizontalDragDistance
            && Math.Abs(delta.Y) < SystemParameters.MinimumVerticalDragDistance) return;
        _pressed = null;
        surface.ReleaseMouseCapture();
        var selected = Selection();
        if (e.LeftButton != MouseButtonState.Pressed || !CheckFiles(selected)) return;
        try
        {
            _dragging = true;
            DragDrop.DoDragDrop(surface, ReceivedFiles.AsFiles(selected.Select(r => r.Path)), DragDropEffects.Copy);
        }
        catch (ExternalException) { Notify("无法拖出，请右键复制原文件后粘贴"); }
        finally { _dragging = false; }
    }

    private bool CheckFiles(Row[] files)
    {
        if (files.Length == 0) return false;
        var missing = files.FirstOrDefault(f => !ReceivedFiles.Exists(f.Path));
        if (missing == null) return true;
        Notify($"文件已移动或不可用：{missing.Name}");
        return false;
    }

    private void FileMenu(object sender, MouseButtonEventArgs e)
    {
        if (sender is not FrameworkElement { DataContext: Row { Available: true } row } surface) return;
        e.Handled = true;
        if (!Rows.SelectedItems.Contains(row)) Rows.SelectedItem = row;
        var selected = Selection();
        var menu = new ContextMenu { PlacementTarget = surface };
        void Add(string text, Action run)
        {
            var item = new MenuItem { Header = text };
            item.Click += (_, _) => run();
            menu.Items.Add(item);
        }
        if (selected.Length == 1 && row.Picture)
        {
            Add("预览图片", () => Preview(row));
            Add("复制图片", () => CopyImage(row));
            menu.Items.Add(new Separator());
        }
        Add(selected.Length > 1 ? $"复制 {selected.Length} 个文件" : "复制原文件", () => CopyFiles(selected));
        Add("复制文件路径", () => CopyFiles(selected, true));
        Add("在文件夹中显示", () => Reveal(row.Path, true));
        menu.IsOpen = true;
    }

    private void FileKey(object sender, KeyEventArgs e)
    {
        var selected = Selection();
        if (selected.Length == 0) return;
        if (e.Key == Key.C && Keyboard.Modifiers == ModifierKeys.Control)
        {
            e.Handled = true;
            if (selected.Length == 1 && selected[0].Picture) CopyImage(selected[0]);
            else CopyFiles(selected);
        }
        else if (e.Key == Key.Enter && Keyboard.Modifiers == ModifierKeys.None && selected.Length == 1)
        {
            e.Handled = true;
            if (selected[0].Picture) Preview(selected[0]); else Reveal(selected[0].Path, true);
        }
    }

    private void QuickCopy(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { DataContext: Row row }) return;
        if (row.Picture) CopyImage(row); else CopyFiles([row]);
    }

    private void CopyFiles(Row[] files, bool pathsOnly = false)
    {
        if (!CheckFiles(files)) return;
        try
        {
            var paths = files.Select(f => f.Path);
            if (pathsOnly) Clipboard.SetText(string.Join(Environment.NewLine, paths));
            else Clipboard.SetDataObject(ReceivedFiles.AsFiles(paths), true);
            Notify(pathsOnly ? "已复制文件路径" : $"已复制 {files.Length} 个文件");
        }
        catch (ExternalException) { Notify("剪贴板正忙，请重试"); }
    }

    private async void CopyImage(Row row)
    {
        if (!CheckFiles([row])) return;
        var isCurrent = _imageCopies.Begin();
        if (isCurrent == null) { Notify("无法访问剪贴板，请重试"); return; }
        var source = await ReceivedFiles.Decode(row.Path);
        if (_stopping || !isCurrent()) return;
        if (source == null) { Notify("图片过大或格式不支持，请右键复制原文件"); return; }
        try
        {
            var data = new DataObject();
            data.SetImage(source);
            using var png = new MemoryStream();
            var encoder = new PngBitmapEncoder();
            encoder.Frames.Add(BitmapFrame.Create(source));
            encoder.Save(png);
            png.Position = 0;
            data.SetData("PNG", png);
            if (!isCurrent()) return;
            Clipboard.SetDataObject(data, true);
            Notify("已复制图片，可直接粘贴");
        }
        catch (Exception ex) when (ex is ExternalException or IOException or InvalidOperationException or NotSupportedException or OutOfMemoryException)
        { if (isCurrent()) Notify("复制失败，请重试或拖出原图"); }
    }

    private async void Preview(Row row)
    {
        if (!CheckFiles([row])) return;
        var image = await ReceivedFiles.Decode(row.Path, 2560);
        if (_stopping || !IsVisible) return;
        if (image == null) { Notify("无法预览，可直接拖出原图或点击定位"); return; }
        var panel = new DockPanel { Background = new SolidColorBrush(Color.FromRgb(24, 31, 45)) };
        var window = new Window { Owner = this, Title = row.Name, Content = panel, WindowStartupLocation = WindowStartupLocation.CenterOwner,
            Width = Math.Min(900, SystemParameters.WorkArea.Width * .88), Height = Math.Min(740, SystemParameters.WorkArea.Height * .88) };
        var bar = new StackPanel { Orientation = Orientation.Horizontal, Background = Brushes.White };
        DockPanel.SetDock(bar, Dock.Bottom);
        panel.Children.Add(bar);
        void Add(string text, Action action)
        {
            var button = new Button { Content = text, Margin = new Thickness(5) };
            button.Click += (_, _) => action();
            bar.Children.Add(button);
        }
        Add("复制图片", () => CopyImage(row));
        Add("复制原文件", () => CopyFiles([row]));
        Add("定位", () => Reveal(row.Path, true));
        Add("关闭  Esc", window.Close);
        panel.Children.Add(new Image { Source = image, Stretch = Stretch.Uniform, Margin = new Thickness(8) });
        window.PreviewKeyDown += (_, e) =>
        {
            if (e.Key == Key.Escape) window.Close();
            if (e.Key == Key.C && Keyboard.Modifiers == ModifierKeys.Control) CopyImage(row);
        };
        window.ShowDialog();
    }
}
