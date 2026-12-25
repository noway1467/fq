using System;
using System.Collections.Generic;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Reflection;
using System.Text;
using System.Windows.Forms;

namespace FeiqLight.Tests
{
    internal static partial class GuestLifetimeTests
    {
        private static void Check(bool value,string message) {if(!value)throw new Exception(message);}
        private static T Field<T>(object value,string name) {return (T)value.GetType().GetField(name,BindingFlags.Instance|BindingFlags.NonPublic|BindingFlags.Public).GetValue(value);}
        private static IEnumerable<Control> Controls(Control parent){foreach(Control child in parent.Controls){yield return child;foreach(Control nested in Controls(child))yield return nested;}}
        private static void Click(GuestWindow window,string field) {Field<Button>(window,field).PerformClick();Application.DoEvents();}
        private static void WaitUntil(Func<bool> condition,string message)
        {
            var deadline=DateTime.UtcNow.AddSeconds(5);
            while(!condition()){if(DateTime.UtcNow>deadline)throw new Exception(message);Application.DoEvents();System.Threading.Thread.Sleep(15);}
        }
        private static void SelectUnit(GuestWindow window,string unit)
        {
            typeof(GuestWindow).GetMethod("SelectLifetimeUnit",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(window,new object[]{unit,true});
            Application.DoEvents();
        }
        private static int FreePort() {var listener=new TcpListener(IPAddress.Loopback,0);listener.Start();int port=((IPEndPoint)listener.LocalEndpoint).Port;listener.Stop();return port;}
        private static string Get(GuestTransfer server,string token)
        {
            var request=(HttpWebRequest)WebRequest.Create("http://127.0.0.1:"+server.Port+"/api/guest");request.Proxy=null;request.Timeout=3000;request.Headers["X-FQ-Guest"]=token;
            using(var response=request.GetResponse())using(var reader=new StreamReader(response.GetResponseStream()))return reader.ReadToEnd();
        }
        private static void Snapshot(Form window,string path)
        {
            window.Refresh();Application.DoEvents();
            using(var image=new Bitmap(window.Width,window.Height)){window.DrawToBitmap(image,window.ClientRectangle);image.Save(path);}
        }
        private static void CheckShareList(string root, string output)
        {
            var store = new LocalStore(Path.Combine(root, "share-list"));
            var settings = new AppSettings { CloseToTray = false, Notifications = false,
                ReceiveFolder = Path.Combine(root, "inbox"), GuestAllowText = true };
            string firstUrl = null, secondUrl = null;
            long deadline = 0;
            string source = Path.Combine(root, "分享目录");
            Directory.CreateDirectory(source);
            const string sourceName = "设置 · 资料 English 长文件名.txt";
            File.WriteAllText(Path.Combine(source, sourceName), "original");
            for (int run = 0; run < 2; run++)
            {
                Theme.Configure(run > 0, "blue");
                using (var node = new LanService(settings, FreePort(), true, "share-list"))
                using (var main = new MainForm(node, store))
                {
                    main.Show();
                    main.PrepareNetworkCallbacks();
                    node.Start();
                    main.NetworkStarted();
                    main.OpenGuest();
                    var window = Field<GuestWindow>(main, "guestWindow");
                    if (run == 0)
                    {
                        typeof(GuestWindow).GetMethod("AddFiles", BindingFlags.Instance | BindingFlags.NonPublic)
                            .Invoke(window, new object[] { new[] { source } });
                        Click(window, "start");
                        var first = Field<GuestTransfer>(window, "session");
                        firstUrl = first.Url("127.0.0.1");
                        deadline = first.Until.Ticks;
                        first.PublishText("仅内存");
                        Click(window, "sharesButton");
                        var list = Field<Form>(window, "shareList");
                        Field<Button>(list, "create").PerformClick();
                        Application.DoEvents();
                        SelectUnit(window, AppSettings.GuestUnitNever);
                        Click(window, "start");
                        secondUrl = Field<GuestTransfer>(window, "session").Url("127.0.0.1");
                        window.Close();
                        Check(first.Active, "关闭窗口结束了分享");
                        File.WriteAllText(Path.Combine(source, "后加.txt"), "new");
                        main.OpenGuest();
                        window = Field<GuestWindow>(main, "guestWindow");
                    }
                    WaitUntil(() => main.GuestShares.Active().Length == 2, "未恢复两条分享");
                    var items = main.GuestShares.Active();
                    var timed = items.Single(link => !link.Server.NeverExpires);
                    var unlimited = items.Single(link => link.Server.NeverExpires);
                    Check(timed.Server.Url(timed.Address) == firstUrl && unlimited.Server.Url(unlimited.Address) == secondUrl,
                        "重启后链接改变");
                    Check(timed.UntilTicks == deadline && timed.Server.Until.Ticks == deadline, "重启延长了分享");
                    string body = Get(timed.Server, timed.Token);
                    Check(body.Contains("长文件名") && !body.Contains("后加.txt"), "恢复时重新枚举了目录");
                    var guestJson = new System.Web.Script.Serialization.JavaScriptSerializer()
                        .DeserializeObject(body) as Dictionary<string, object>;
                    var fileObj = ((object[])guestJson["files"])[0] as Dictionary<string, object>;
                    var downloadReq = (HttpWebRequest)WebRequest.Create(
                        "http://127.0.0.1:" + timed.Server.Port + "/file?id=" + fileObj["id"]);
                    downloadReq.Proxy = null;
                    downloadReq.Timeout = 3000;
                    downloadReq.Headers["X-FQ-Guest"] = timed.Token;
                    using (var resp = downloadReq.GetResponse())
                    using (var ms = new MemoryStream())
                    {
                        resp.GetResponseStream().CopyTo(ms);
                        Check(Encoding.UTF8.GetString(ms.ToArray()) == "original", "恢复后文件内容字节不一致");
                    }
                    Click(window, "sharesButton");
                    var panel = Field<Form>(window, "shareList");
                    Snapshot(panel, Path.Combine(output, run == 0 ? "list-light.png" : "list-dark.png"));
                    try
                    {
                        I18n.Configure("en");
                        main.ApplyLanguage();
                        Check(Controls(panel).OfType<Label>().Any(label => label.Text == sourceName),
                            "英文分享列表改写了文件名");
                    }
                    finally
                    {
                        I18n.Configure("zh");
                        main.ApplyLanguage();
                    }
                    if (run == 1)
                    {
                        Check(timed.Server.Texts(true).Length == 0, "重启恢复了文本");
                        var rows = Field<Panel>(panel, "rows");
                        var row = rows.Controls.Cast<Control>().Single(control => control.Tag == timed);
                        using (File.Open(timed.StoragePath, FileMode.Open, FileAccess.Read, FileShare.Read))
                        {
                            main.GuestShares.End(unlimited.Server, GuestTransfer.StopReason.Manual);
                            Check(timed.Server.Active && !unlimited.Server.Active, "逐条停止误关其他链接");
                            row.Controls[2].Controls.OfType<Button>().Single(button => button.Text == "结束分享").PerformClick();
                            Check(timed.Server.Active && File.Exists(timed.StoragePath), "撤销写盘失败后丢失分享");
                        }
                        main.GuestShares.End(timed.Server, GuestTransfer.StopReason.Manual);
                        Check(!File.Exists(timed.StoragePath) && !File.Exists(unlimited.StoragePath), "已结束分享没有撤销");
                    }
                    panel.Close();
                    main.ExitApplication();
                }
            }
        }

        [STAThread] public static int Main(string[] args)
        {
            try {
                Application.EnableVisualStyles();
                string root=Path.GetFullPath(args[0]),output=Path.GetFullPath(args[1]);Directory.CreateDirectory(root);Directory.CreateDirectory(output);
                var store=new LocalStore(Path.Combine(root,"settings"));
                File.WriteAllText(Path.Combine(store.Root,"settings.json"),"{\"Nickname\":\"旧设置\",\"SettingsRevision\":1}",new UTF8Encoding(false));
                AppSettings legacy=store.LoadSettings();
                Check(legacy.GuestLifetimeMinutes==60&&legacy.GuestLifetimeUnit==AppSettings.GuestUnitMinutes&&!legacy.GuestAllowUpload&&!legacy.GuestAllowText,"旧设置缺键未回退默认配置");
                foreach(int invalid in new[]{0,-1,AppSettings.MaxGuestLifetimeMinutes+1,Int32.MaxValue}) {
                    File.WriteAllText(Path.Combine(store.Root,"settings.json"),"{\"Nickname\":\"旧设置\",\"GuestLifetimeMinutes\":"+invalid+"}",new UTF8Encoding(false));
                    Check(store.LoadSettings().GuestLifetimeMinutes==60,"非法持久值没有回退默认："+invalid);
                }
                File.WriteAllText(Path.Combine(store.Root,"settings.json"),"{\"Nickname\":\"不过期\",\"GuestLifetimeUnit\":\"never\",\"GuestLifetimeMinutes\":0,\"GuestAllowUpload\":true,\"GuestAllowText\":true}",new UTF8Encoding(false));
                AppSettings neverSaved=store.LoadSettings();
                Check(neverSaved.GuestLifetimeMinutes==0&&neverSaved.GuestLifetimeUnit==AppSettings.GuestUnitNever&&neverSaved.GuestAllowUpload&&neverSaved.GuestAllowText,"不过期或开关配置未读出");
                Console.WriteLine("PASS 旧设置缺键、非法值回退及不过期配置反序列化");
                foreach(bool dark in new[]{false,true}) {
                    Theme.Configure(dark,"blue");
                    var settings=new AppSettings{CloseToTray=false,Notifications=false,DarkMode=dark,ReceiveFolder=Path.Combine(root,"received"),GuestLifetimeMinutes=60};store.SaveSettings(settings);
                    using(var node=new LanService(settings,FreePort(),true,"guest-lifetime"))
                    using(var main=new MainForm(node,store))
                    using(var window=new GuestWindow(main,node)) {
                        main.Show();window.Show();Application.DoEvents();var input=Field<TextBox>(window,"lifetime");
                        Control defaultSave=Field<Button>(window,"saveLifetime");Check(defaultSave.Parent.ClientRectangle.Contains(defaultSave.Bounds),"默认窗口有效期按钮越界");
                        RoundedButton unitButton=Field<RoundedButton>(window,"lifetimeUnitButton");
                        Check(unitButton!=null&&unitButton.Visible&&unitButton.Text=="分钟"&&unitButton.Parent==input.Parent,"有效期单位下拉未嵌入输入框");
                        Check(input.Text=="60","UI 默认值");
                        Check(!Field<ToggleSwitch>(window,"upload").Checked&&!Field<ToggleSwitch>(window,"allowText").Checked,"访客开关不是默认关闭");
                        Check(input.BorderStyle==BorderStyle.None&&input.Parent is RoundedInput,"有效期仍使用原生方框");
                        Check(input.Parent.Top==defaultSave.Top&&input.Parent.Height==defaultSave.Height,"有效期与按钮未对齐");
                        input.Focus();Application.DoEvents();Snapshot(window,Path.Combine(output,"guest-lifetime-focused-"+(dark?"dark":"light")+".png"));
                        string folder=Path.Combine(root,"目录-"+(dark?"暗":"亮"));Directory.CreateDirectory(Path.Combine(folder,"子目录"));File.WriteAllText(Path.Combine(folder,"子目录","中文 English 长文件名.txt"),"folder");
                        typeof(GuestWindow).GetMethod("AddFiles",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(window,new object[]{new[]{folder}});
                        Check(Field<ListBox>(window,"files").Items.Count==1,"文件夹入口未展开文件");
                        Check(Field<Button>(window,"chooseFolder").Visible,"文件夹按钮不可见");
                        foreach(string invalid in new[]{"","0","-1","1.5","abc","999999999"}) {
                            input.Text=invalid;Click(window,"saveLifetime");
                            Check(store.LoadSettings().GuestLifetimeMinutes==60,"非法 UI 输入被保存："+invalid);
                            Check(Field<Label>(window,"state").Text.Contains("整数"),"缺少范围错误提示");
                        }
                        SelectUnit(window,AppSettings.GuestUnitHours);
                        input.Text="3";
                        typeof(Control).GetMethod("OnLeave",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(input,new object[]{EventArgs.Empty});
                        Check(store.LoadSettings().GuestLifetimeMinutes==180&&store.LoadSettings().GuestLifetimeUnit==AppSettings.GuestUnitHours,"失焦未自动保存有效期");
                        input.Text="2";
                        typeof(Control).GetMethod("OnKeyDown",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(input,new object[]{new KeyEventArgs(Keys.Enter)});
                        Check(store.LoadSettings().GuestLifetimeMinutes==120&&store.LoadSettings().GuestLifetimeUnit==AppSettings.GuestUnitHours,"回车未自动保存小时单位有效期");
                        using(var timer=new Timer{Interval=30}) {
                            timer.Tick+=delegate {var dialog=Application.OpenForms.OfType<SettingsDialog>().FirstOrDefault();if(dialog!=null){timer.Stop();((Button)dialog.AcceptButton).PerformClick();}};
                            timer.Start();main.OpenSettings();
                        }
                        Check(node.Settings.GuestLifetimeMinutes==120&&node.Settings.GuestLifetimeUnit==AppSettings.GuestUnitHours&&store.LoadSettings().GuestLifetimeMinutes==120,"保存普通设置覆盖有效期或单位");
                        Field<ToggleSwitch>(window,"upload").Checked=true;
                        Field<ToggleSwitch>(window,"allowText").Checked=true;
                        Application.DoEvents();
                        Check(store.LoadSettings().GuestAllowUpload&&store.LoadSettings().GuestAllowText,"切换开关未立即持久化");
                        // 故障注入：锁定 settings.json 时写盘失败，回滚内存与开关；解锁后恢复重投成功。
                        string settingsPath=Path.Combine(store.Root,"settings.json");
                        using(new FileStream(settingsPath,FileMode.Open,FileAccess.Read,FileShare.None)) {
                            Field<ToggleSwitch>(window,"allowText").Checked=false;
                            Application.DoEvents();
                            Check(Field<ToggleSwitch>(window,"allowText").Checked&&node.Settings.GuestAllowText,"写盘失败未回滚文本开关");
                        }
                        Field<ToggleSwitch>(window,"allowText").Checked=false;Application.DoEvents();
                        Check(!Field<ToggleSwitch>(window,"allowText").Checked&&!store.LoadSettings().GuestAllowText,"解锁后切换开关保存失败");
                        Field<ToggleSwitch>(window,"allowText").Checked=true;Application.DoEvents();
                        Click(window,"start");var session=Field<GuestTransfer>(window,"session");
                        Check(session!=null&&session.Active&&!session.NeverExpires,"创建链接失败");
                        Check((session.Until-DateTime.UtcNow).TotalMinutes>119.8&&(session.Until-DateTime.UtcNow).TotalMinutes<=120,"链接没有使用设置值");
                        Check(!input.Enabled&&!unitButton.Enabled&&!Field<Button>(window,"saveLifetime").Enabled,"当前会话允许修改有效期");
                        Check(Get(session,session.Token).Contains(session.Until.ToString("o")),"网页到期时间与会话不同");
                        var data=new System.Web.Script.Serialization.JavaScriptSerializer().DeserializeObject(Get(session,session.Token)) as Dictionary<string,object>;
                        Check(Convert.ToInt64(data["remainingMilliseconds"])>119*60000L&&!(bool)data["neverExpires"],"网页没有服务端剩余时长");
                        Check(Get(session,session.Token).Contains("relativePath"),"窗口到服务端丢失目录路径");
                        try{Get(session,new string('0',64));throw new Exception("接受无效令牌");}catch(WebException e){Check(((HttpWebResponse)e.Response).StatusCode==HttpStatusCode.Forbidden,"令牌错误状态");e.Response.Close();}
                        string suffix=dark?"dark":"light";
                        Snapshot(window,Path.Combine(output,"guest-active-"+suffix+".png"));
                        Control qrCard = Field<Control>(window, "qrCard");
                        PictureBox qrImage = Field<PictureBox>(window, "qrImage");
                        Control pill = Field<Control>(window, "permissionPill");
                        Label pillLabel = Field<Label>(window, "permissionLabel");
                        Check(qrCard.Visible && qrImage.Image != null, "激活态宽屏未显示内嵌二维码");
                        Check(pill.Visible && pillLabel.Text.Contains("允许上传") && pillLabel.Text.Contains("文本互传") && pillLabel.Text.Contains("127.0.0.1"),
                            "激活态未显示完整只读权限胶囊：" + pillLabel.Text);
                        Check(qrCard.Parent.ClientRectangle.Contains(qrCard.Bounds) && pill.Parent.ClientRectangle.Contains(pill.Bounds),
                            "宽屏二维码卡片或权限胶囊越界");
                        window.Size = window.MinimumSize;
                        Application.DoEvents();
                        Control save = Field<Button>(window, "saveLifetime");
                        Control linkBlock = Field<Control>(window, "linkBlock");
                        Check(!save.Visible && !input.Visible && linkBlock.Visible, "开放中仍显示新建选项");
                        Check(linkBlock.Parent.ClientRectangle.Contains(linkBlock.Bounds), "分享链接超出窗口");
                        Control copy = Field<Button>(window, "copy"), qr = Field<Button>(window, "qr");
                        Check(copy.Visible && qr.Visible && copy.Height == qr.Height && copy.Right < qr.Left
                            && qr.Parent.ClientRectangle.Contains(qr.Bounds), "复制和二维码按钮尺寸或间距异常");
                        Check(!qrCard.Visible && pill.Visible && pill.Parent.ClientRectangle.Contains(pill.Bounds),
                            "窄屏未收起内嵌二维码或权限胶囊越界");
                        ((Button)qr).PerformClick();
                        Application.DoEvents();
                        Form qrDialog = Field<Form>(window, "qrDialog");
                        Check(qrDialog != null && qrDialog.Visible, "点击二维码未打开原生二维码小窗");
                        qrDialog.Size = qrDialog.MinimumSize;
                        Application.DoEvents();
                        PictureBox dialogQrBox = Field<PictureBox>(qrDialog, "qrBox");
                        Label dialogSummary = Field<Label>(qrDialog, "summaryLabel");
                        TextBox dialogUrlBox = Field<TextBox>(qrDialog, "urlBox");
                        Bitmap dialogQrMin = dialogQrBox.Image as Bitmap;
                        Check(dialogQrMin != null &&
                            dialogQrMin.Width <= dialogQrBox.ClientSize.Width &&
                            dialogQrMin.Height <= dialogQrBox.ClientSize.Height,
                            "最小尺寸二维码弹窗裁切了码区");
                        Check(dialogQrMin.GetPixel(0, 0).ToArgb() == Color.White.ToArgb() &&
                            dialogQrMin.GetPixel(dialogQrMin.Width - 1, dialogQrMin.Height - 1).ToArgb() == Color.White.ToArgb(),
                            "二维码安静区缺失");
                        MethodInfo refreshQr = typeof(GuestWindow).GetMethod(
                            "RefreshInlineQr", BindingFlags.Instance | BindingFlags.NonPublic);
                        refreshQr.Invoke(window, null);
                        Check(ReferenceEquals(dialogQrMin, Field<Bitmap>(qrDialog, "qrBitmap")),
                            "未变化时刷新不应重复重建二维码位图");
                        bool previousUpload = node.Settings.GuestAllowUpload;
                        node.Settings.GuestAllowUpload = false;
                        GuestLink otherLink = main.GuestShares.Create(new SendBatch.Item[0], "127.0.0.1");
                        node.Settings.GuestAllowUpload = previousUpload;
                        try
                        {
                            Button qrCopy = Field<Button>(qrDialog, "copyButton");
                            IDataObject original = Clipboard.GetDataObject();
                            try
                            {
                                qrCopy.PerformClick();
                                Check(qrCopy.Text == "已复制", "二维码复制未反馈");
                            }
                            finally
                            {
                                if (original != null) Clipboard.SetDataObject(original, true);
                                else Clipboard.Clear();
                            }
                            Click(window, "sharesButton");
                            Form switchList = Field<Form>(window, "shareList");
                            Control otherRow = Field<Panel>(switchList, "rows").Controls.Cast<Control>()
                                .Single(row => ReferenceEquals(row.Tag, otherLink));
                            Controls(otherRow).OfType<Button>().Single(b => b.Text == "查看详情").PerformClick();
                            Application.DoEvents();
                            Bitmap switchedQr = Field<Bitmap>(qrDialog, "qrBitmap");
                            Check(ReferenceEquals(qrDialog, Field<Form>(window, "qrDialog")) && qrDialog.Visible &&
                                dialogUrlBox.Text == otherLink.Server.Url(otherLink.Address) &&
                                dialogSummary.Text.Contains("文本互传") && !dialogSummary.Text.Contains("仅下载") &&
                                !dialogSummary.Text.Contains("允许上传") &&
                                pillLabel.Text == dialogSummary.Text &&
                                switchedQr != null && !ReferenceEquals(dialogQrMin, switchedQr),
                                "纯文本分享切换后二维码或权限不符：" + dialogSummary.Text);
                            Check(qrCopy.Text == "复制链接", "新链接沿用了旧链接的已复制提示");
                            GuestLink primaryLink = main.GuestShares.Active()
                                .Single(link => ReferenceEquals(link.Server, session));
                            Click(window, "sharesButton");
                            switchList = Field<Form>(window, "shareList");
                            Control primaryRow = Field<Panel>(switchList, "rows").Controls.Cast<Control>()
                                .Single(row => ReferenceEquals(row.Tag, primaryLink));
                            Controls(primaryRow).OfType<Button>().Single(b => b.Text == "查看详情").PerformClick();
                            Application.DoEvents();
                            Check(dialogUrlBox.Text == session.Url("127.0.0.1") &&
                                dialogSummary.Text.Contains("允许上传"),
                                "切回原活跃分享详情后二维码弹窗未恢复原链接与权限摘要");
                        }
                        finally
                        {
                            main.GuestShares.End(otherLink.Server, GuestTransfer.StopReason.Manual);
                            Application.DoEvents();
                        }
                        string previousLang = I18n.Language;
                        try
                        {
                            Click(window, "textTransfer");
                            var textPanel = Field<GuestTextWindow>(window, "textWindow");
                            Field<ChatEditor>(textPanel, "draft").Text = "设置";
                            I18n.Configure("en");
                            window.ApplyLanguage();
                            Application.DoEvents();
                            Check(textPanel.Text == "Text Exchange" &&
                                Field<ChatEditor>(textPanel, "draft").Text == "设置",
                                "文本互传窗口切语失败或改写了草稿");
                            textPanel.Close();
                            Check(qrDialog.Text == "Web Drop QR Code" &&
                                dialogSummary.Text.Contains("Allow Upload") &&
                                dialogSummary.Text.Contains("Text Exchange") &&
                                pillLabel.Text.Contains("Allow Upload"),
                                "切换英文后二维码弹窗权限摘要未同步：" + dialogSummary.Text);
                        }
                        finally
                        {
                            I18n.Configure(previousLang);
                            window.ApplyLanguage();
                            Application.DoEvents();
                        }
                        qrDialog.Close();
                        Application.DoEvents();
                        Check(Field<Form>(window, "qrDialog") == null, "关闭二维码弹窗后未清空 qrDialog 引用");
                        ((Button)qr).PerformClick();
                        Application.DoEvents();
                        Check(Field<Form>(window, "qrDialog") != null, "关闭后再次点击二维码未能重新打开");
                        // 打开分享列表并验证复制链接 1.8s 自动复原计时器
                        Click(window, "sharesButton");
                        Application.DoEvents();
                        Form shareList = Field<Form>(window, "shareList");
                        Check(shareList != null && shareList.Visible, "分享列表窗口未打开");
                        Button listCopy = Controls(shareList).OfType<Button>().First(b => b.Text == "复制链接");
                        IDataObject savedClip = Clipboard.GetDataObject();
                        try
                        {
                            listCopy.PerformClick();
                            Check(listCopy.Text == "已复制" || listCopy.Text == "请重试", "列表复制按钮未进入反馈状态");
                            var timers = (Dictionary<Button, Timer>)shareList.GetType()
                                .GetField("copyResetTimers", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(shareList);
                            Check(timers.ContainsKey(listCopy) && timers[listCopy].Interval == 1800, "列表复制按钮未注册 1.8s 复原计时器");
                            typeof(Timer).GetMethod("OnTick", BindingFlags.Instance | BindingFlags.NonPublic).Invoke(timers[listCopy], new object[] { EventArgs.Empty });
                            Check(listCopy.Text == "复制链接", "列表复制按钮计时到期未复原");
                        }
                        finally { if (savedClip != null) Clipboard.SetDataObject(savedClip, true); shareList.Close(); }
                        Snapshot(window,Path.Combine(output,"guest-min-"+suffix+".png"));
                        window.Stop();WaitUntil(()=>Field<GuestTransfer>(window,"session")==null,"主动关闭未完成清理");Check(!session.Active,"主动关闭未失效");
                        Check(Field<Bitmap>(window, "cachedQrBitmap") == null && Field<Form>(window, "qrDialog") == null,
                            "停止会话未清理内嵌二维码位图或未关闭原生二维码窗");
                        Check(!linkBlock.Visible && save.Visible && save.Parent.ClientRectangle.Contains(save.Bounds),
                            "最小窗口的新建分享布局异常");
                        Check(input.Parent.ClientRectangle.Contains(unitButton.Bounds), "最小窗口单位选择按钮越界");
                        Button[] actions = new[] { "choose", "chooseFolder", "removeBtn", "clearBtn" }
                            .Select(name => Field<Button>(window, name)).ToArray();
                        foreach (Button action in actions)
                        {
                            Check(action.Visible && action.Parent.ClientRectangle.Contains(action.Bounds), "文件工具栏越界");
                            Check(!actions.Any(other => other != action && other.Bounds.IntersectsWith(action.Bounds)), "文件工具栏重叠");
                        }
                        Check(Field<ToggleSwitch>(window,"allowText").Checked&&Field<ToggleSwitch>(window,"upload").Checked,"结束会话清空了已持久化的访客开关");
                        // 不过期模式：输入框只读禁用、开启会话永不过期并正确返回 JSON
                        SelectUnit(window,AppSettings.GuestUnitNever);
                        Check(input.ReadOnly&&unitButton.Text=="不过期","不过期模式未切换为只读");
                        Click(window,"start");session=Field<GuestTransfer>(window,"session");
                        Check(session!=null&&session.Active&&session.NeverExpires&&session.RemainingMilliseconds==-1,"不过期会话创建失败");
                        var neverData=new System.Web.Script.Serialization.JavaScriptSerializer().DeserializeObject(Get(session,session.Token)) as Dictionary<string,object>;
                        Check((bool)neverData["neverExpires"]&&neverData["until"]==null&&neverData["remainingMilliseconds"]==null,"不过期网页 JSON 字段错误");
                        Check(Field<Control>(window, "statusChip").AccessibleName.Contains("不过期"), "不过期状态文案未显示");
                        window.Stop();WaitUntil(()=>Field<GuestTransfer>(window,"session")==null,"不过期会话关闭未完成清理");Check(!session.Active,"不过期会话无法手动关闭");
                        // 切回分钟并验证到期清文本与自动结束
                        SelectUnit(window,AppSettings.GuestUnitMinutes);
                        input.Text="1";Click(window,"start");session=Field<GuestTransfer>(window,"session");
                        Check(session!=null&&session.Active,"重新开启失败："+Field<Label>(window,"state").Text);
                        session.PublishText("到期后必须清空的文本");Click(window,"textTransfer");
                        GuestTextWindow textWindow=Field<GuestTextWindow>(window,"textWindow");Check(textWindow!=null,"新会话未显示文本互传窗口");ChatEditor textDraft=Field<ChatEditor>(textWindow,"draft");textDraft.Text="未发送草稿";
                        typeof(GuestTransfer).GetField("Until",BindingFlags.Instance|BindingFlags.NonPublic).SetValue(session,DateTime.UtcNow.AddSeconds(-1));
                        Check(session.Active,"显示时刻变化不应改变实际会话有效期");
                        typeof(GuestTransfer).GetField("lifetimeMilliseconds",BindingFlags.Instance|BindingFlags.NonPublic).SetValue(session,0L);
                        Check(!session.Active,"到期仍活跃");
                        Application.DoEvents();Check(session.Texts(true).Length==0&&!textWindow.Visible&&textDraft.Text.Length==0,"到期没有清空文本队列、小窗和草稿");
                        try{Get(session,session.Token);throw new Exception("到期链接仍授权");}catch(WebException e){Check(((HttpWebResponse)e.Response).StatusCode==HttpStatusCode.Gone,"到期状态");e.Response.Close();}
                        typeof(Timer).GetMethod("OnTick",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(Field<Timer>(window,"timer"),new object[]{EventArgs.Empty});
                        WaitUntil(()=>Field<GuestTransfer>(window,"session")==null,"到期后界面未完成清理");
                        Check(Field<Label>(window,"state").Text.Contains("到期"),"界面没有结束并提示到期");
                        SelectUnit(window,AppSettings.GuestUnitDays);
                        input.Text="60";Click(window,"saveLifetime");
                        Snapshot(window,Path.Combine(output,"guest-ended-"+suffix+".png"));
                        window.Close();main.ExitApplication();
                    }
                    AppSettings reloaded=store.LoadSettings();
                    Check(reloaded.GuestLifetimeMinutes==60*1440&&reloaded.GuestLifetimeUnit==AppSettings.GuestUnitDays&&reloaded.GuestAllowUpload&&reloaded.GuestAllowText,"重读设置丢失天数或访客开关");
                    using(var node=new LanService(reloaded,FreePort(),true,"guest-restart"))using(var main=new MainForm(node,store))using(var window=new GuestWindow(main,node)) {
                        Check(Field<TextBox>(window,"lifetime").Text=="60"&&Field<RoundedButton>(window,"lifetimeUnitButton").Text=="天数"&&Field<ToggleSwitch>(window,"upload").Checked&&Field<ToggleSwitch>(window,"allowText").Checked&&Field<GuestTransfer>(window,"session")==null,"重启未恢复访客配置或误恢复旧链接");
                        main.ExitApplication();
                    }
                    Console.WriteLine("PASS "+(dark?"深色":"浅色")+" UI 多单位/不过期/配置持久化/写失败回滚/重启及截图");
                }
                // 超过 49.7 天（.NET Timer 原生上限）的长时长和不过期均可正常创建
                using(var longServer=new GuestTransfer(new string[0],Path.Combine(root,"received"),true,true,60*1440))Check(longServer.Active&&!longServer.NeverExpires&&(longServer.Until-DateTime.UtcNow).TotalDays>59.9,"60天长时长创建失败");
                using(var neverServer=new GuestTransfer(new string[0],Path.Combine(root,"received"),true,true,0))Check(neverServer.Active&&neverServer.NeverExpires,"不过期构造器失败");
                try{using(var server=new GuestTransfer(new string[0],Path.Combine(root,"received"),true,true,AppSettings.MaxGuestLifetimeMinutes+1)){}throw new Exception("构造器允许超限");}catch(ArgumentException){}
                Console.WriteLine("PASS 长时长分段定时、不过期构造与超限拒绝");
                CheckShareList(root, output);
                CheckRecoveryAndPendingList(root, output);
                CheckDetailExitAndEmptyPaint(root, output);
                CheckNetworkIdentityBoundaries(root);
                Console.WriteLine("PASS 多分享列表、待恢复管理、详情退出、空态重绘与网络身份边界\nTOTAL 8 passed, 0 failed");
                return 0;
            }catch(Exception error){Console.Error.WriteLine(error);return 1;}
        }
    }
}
