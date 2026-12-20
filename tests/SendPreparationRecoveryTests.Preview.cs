using System;
using System.Collections.Generic;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Windows.Forms;
using FeiqLight;

internal static partial class SendPreparationRecoveryTests
{
    private static void PreparationPreviewLayout(string root)
    {
        using (var f = new Fixture(Path.Combine(root, "preview-layout")))
        {
            string portrait = Path.Combine(f.Store.Root, "竖图 中文 English.png");
            string second = Path.Combine(f.Store.Root, "第二张竖图.png");
            using (var bitmap = new Bitmap(200, 800))
            using (var graphics = Graphics.FromImage(bitmap))
            {
                graphics.Clear(Color.SteelBlue);
                graphics.FillEllipse(Brushes.Gold, 25, 180, 150, 150);
                bitmap.Save(portrait);
                bitmap.Save(second);
            }
            string folder = Directory.CreateDirectory(Path.Combine(f.Store.Root, "空文件夹")).FullName;
            string empty = Path.Combine(f.Store.Root, "empty.txt");
            string last = Path.Combine(f.Store.Root, "最后一项.txt");
            File.WriteAllText(empty, "");
            File.WriteAllText(last, "查看全部必须包含末项");
            string[] paths = { portrait, second, f.Source, folder, empty, last };
            string caption = "配文 中文 English " + new string('长', 180);
            Check(f.Chat.ForwardContent(caption, paths), "混合附件未进入准备队列");
            Preparations(f.Chat).Single().Cancel();
            Pump(() => Preparations(f.Chat).Any(p => p.Submit != null && p.Details != null),
                "取消后未保留可重发且有大小信息的草稿");
            var card = Preparations(f.Chat).Single();
            var history = (BubbleHistory)Field(f.Chat, "history");
            history.Dock = DockStyle.None;
            history.Location = Point.Empty;
            history.Size = new Size(600, 1600);
            SavePreparationPreview(history, "draft-preview-initial.png");
            foreach (bool dark in new[] { false, true })
            {
                f.Local.Settings.FollowSystemTheme = false;
                f.Local.Settings.DarkMode = dark;
                typeof(MainForm).GetMethod("ApplyThemeMode", BindingFlags.NonPublic | BindingFlags.Instance)
                    .Invoke(f.Main, new object[] { dark });
                foreach (int width in new[] { 280, 600 })
                {
                    history.Size = new Size(width, 620);
                    history.SetPreparations(new[] { card }, true);
                    history.Refresh();
                    Pump(() => ((Dictionary<string, Bitmap>)Field(history, "previews")).ContainsKey(portrait) &&
                        ((Dictionary<string, Bitmap>)Field(history, "previews")).ContainsKey(second),
                        "图片缩略图未完成");
                    SavePreparationPreview(history, "draft-preview-" + width + "-" + dark + ".png");
                    Rectangle bubble = (Rectangle)Field(history, "firstPreparation");
                    int heightLimit = (int)Math.Round(360 * history.DeviceDpi / 96.0);
                    Console.WriteLine("PREVIEW width=" + width + " bubble=" + bubble);
                    Check(bubble.Height <= heightLimit, "多文件预览逐张展开大图，挤满气泡");
                    var tips = (List<Tuple<Rectangle, string>>)Field(history, "preparationTips");
                    var rows = tips.Where(t => paths.Contains(t.Item2)).ToArray();
                    Check(rows.Length == BubbleHistory.PreviewLimit, "预览数量不符合上限");
                    Check(rows.All(t => bubble.Contains(t.Item1)), "混合附件预览溢出气泡");
                    foreach (string label in new[] { card.ActionText, card.CancelText })
                    {
                        Rectangle action = tips.Single(t => t.Item2 == label).Item1;
                        Check(history.ClientRectangle.Contains(action) && action.Right < bubble.Left,
                            "重发或取消图标未完整放在气泡左侧");
                    }
                    Rectangle cancel = tips.Single(t => t.Item2 == card.CancelText).Item1;
                    Rectangle retry = tips.Single(t => t.Item2 == card.ActionText).Item1;
                    Check(cancel.Bottom <= retry.Top && cancel.Left == retry.Left,
                        "草稿操作顺序必须是左上取消、左下重试");
                }
                ClickPreparationConfirmation(history, card.ActionText, false, "重新发送", paths, f.Target.DisplayName);
                Check(f.Inbox.IsEmpty && Preparations(f.Chat).Length == 1, "返回重发确认时丢失或发出了草稿");
                ClickPreparationConfirmation(history, card.CancelText, false, "丢弃草稿", paths, null);
                Check(Preparations(f.Chat).Length == 1, "返回丢弃确认时误删草稿");
            }
            var all = ((List<Tuple<Rectangle, Action>>)Field(history, "preparationCancelHits"))
                .Single(hit => hit.Item1.Height == (int)Math.Round(30 * history.DeviceDpi / 96.0));
            using (var close = new System.Windows.Forms.Timer { Interval = 25 })
            {
                string displayed = null;
                close.Tick += delegate
                {
                    var dialog = Application.OpenForms.OfType<MessageTextDialog>().FirstOrDefault();
                    if (dialog == null) return;
                    close.Stop();
                    displayed = AllControls(dialog).OfType<RichTextBox>().Single().Text;
                    dialog.Close();
                };
                close.Start();
                ClickPreparation(history, all.Item1, 1);
                Check(displayed != null && paths.All(displayed.Contains), "查看全部未列出整批路径");
            }
            history.SetPreparations(new[] { new BubbleHistory.Preparation
            {
                Paths = new[] { portrait }, Details = new[] { "1 KB" }, Status = card.Status, Name = portrait
            } }, true);
            SavePreparationPreview(history, "draft-preview-single.png");
            Check(((Rectangle)Field(history, "firstPreparation")).Height > 200 * history.DeviceDpi / 96,
                "单张媒体丢失大图预览");
            string unavailableVideo = Path.Combine(f.Store.Root, "不可解码视频.mp4");
            File.WriteAllBytes(unavailableVideo, new byte[0]);
            history.Size = new Size(280, 620);
            history.SetPreparations(new[] { new BubbleHistory.Preparation
            {
                Paths = new[] { unavailableVideo, empty }, Details = new[] { "0 B", "0 B" },
                Status = card.Status, Name = unavailableVideo
            } }, true);
            history.Refresh();
            Pump(() => ((Dictionary<string, Bitmap>)Field(history, "previews")).ContainsKey(unavailableVideo),
                "不可解码视频未结束缩略图请求");
            SavePreparationPreview(history, "draft-preview-unavailable-video.png");
            string[] textPaths = { empty, last };
            string[] shortDetails = { "0 B" };
            history.SetPreparations(new[] { new BubbleHistory.Preparation
            {
                Paths = textPaths, Details = shortDetails, Status = card.Status, Name = empty
            } }, true);
            SavePreparationPreview(history, "draft-preview-short-details.png");
            Rectangle withoutCaption = (Rectangle)Field(history, "firstPreparation");
            Check(((List<Tuple<Rectangle, string>>)Field(history, "preparationTips"))
                .Count(tip => textPaths.Contains(tip.Item2)) == textPaths.Length, "详情未齐时未绘制全部文件");
            foreach (string body in new[] { caption, " \r\n " })
            {
                history.SetPreparations(new[] { new BubbleHistory.Preparation
                {
                    Paths = textPaths, Details = shortDetails, Status = card.Status, Name = empty, Body = body
                } }, false);
                bool hasCaption = !String.IsNullOrWhiteSpace(body);
                SavePreparationPreview(history, "draft-preview-caption-" + hasCaption + ".png");
                Rectangle current = (Rectangle)Field(history, "firstPreparation");
                int captionHeight = hasCaption ? history.Font.Height +
                    (int)Math.Round(5 * history.DeviceDpi / 96.0) : 0;
                Check(current.Height == withoutCaption.Height + captionHeight &&
                    current.Bottom == withoutCaption.Bottom, "切换配文有无未重排气泡高度或贴底位置");
                Check(((List<Tuple<Rectangle, string>>)Field(history, "preparationTips"))
                    .All(tip => current.Contains(tip.Item1)), "切换配文后内容溢出气泡");
            }
            history.SetPreparations(new[] { card }, true);
            ClickPreparationConfirmation(history, card.CancelText, true, "丢弃草稿", paths, null);
            Check(Preparations(f.Chat).Length == 0 && f.Store.LoadPreparationDrafts(f.Target.Id).Count == 0,
                "点击左侧丢弃图标未清除草稿");
            Check(paths.All(path => File.Exists(path) || Directory.Exists(path)), "丢弃删除了原文件");
            history.SetPreparations(new BubbleHistory.Preparation[0], false);
            SavePreparationPreview(history, "draft-preview-empty.png");
            Check(((List<Tuple<Rectangle, Action>>)Field(history, "preparationCancelHits")).Count == 0,
                "空列表残留可点击操作");
        }
    }

    private static void SavePreparationPreview(BubbleHistory history, string name)
    {
        using (var image = new Bitmap(history.Width, history.Height))
        {
            history.DrawToBitmap(image, new Rectangle(Point.Empty, image.Size));
            image.Save(Path.Combine(output, name));
        }
    }

    private static void ClickPreparation(BubbleHistory history, Rectangle area, int clicks)
    {
        var args = new MouseEventArgs(MouseButtons.Left, clicks, area.Left + area.Width / 2,
            area.Top + area.Height / 2, 0);
        foreach (string name in new[] { "OnMouseDown", "OnMouseUp" })
            typeof(BubbleHistory).GetMethod(name, BindingFlags.Instance | BindingFlags.NonPublic)
                .Invoke(history, new object[] { args });
    }

    private static void ClickPreparationConfirmation(BubbleHistory history, string label, bool accept,
        string action, string[] paths, string detail)
    {
        history.Refresh();
        var tips = (List<Tuple<Rectangle, string>>)Field(history, "preparationTips");
        Rectangle area = tips.Single(t => t.Item2 == label).Item1;
        using (var close = new System.Windows.Forms.Timer { Interval = 25 })
        {
            string displayed = null, button = null;
            close.Tick += delegate
            {
                var dialog = Application.OpenForms.OfType<ConfirmDialog>().FirstOrDefault();
                if (dialog == null) return;
                close.Stop();
                displayed = dialog.Text + "\n" + String.Join("\n", AllControls(dialog).Select(c => c.Text));
                button = ((Control)dialog.AcceptButton).Text;
                using (var image = new Bitmap(dialog.Width, dialog.Height))
                {
                    dialog.DrawToBitmap(image, new Rectangle(Point.Empty, image.Size));
                    image.Save(Path.Combine(output, "draft-confirm-" + action + "-" + accept + "-" + Theme.Dark + ".png"));
                }
                if (accept) dialog.AcceptButton.PerformClick();
                else dialog.CancelButton.PerformClick();
            };
            close.Start();
            ClickPreparation(history, area, 2);
            Check(displayed == null, "双击的第二下误触草稿操作");
            ClickPreparation(history, area, 1);
            Check(displayed != null && button == action, "图标确认框动作不正确");
            Check(displayed.Contains("共 " + paths.Length + " 项"), "确认框未明确整批数量");
            if (action == "丢弃草稿")
                Check(!displayed.Contains("原文件保留") && !paths.Any(displayed.Contains),
                    "删除确认包含多余说明或路径清单");
            else
                Check(displayed.Contains(detail) && paths.All(displayed.Contains), "重发确认缺少目标或整批范围");
        }
    }
}
