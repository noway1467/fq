using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Runtime.InteropServices;
using System.Windows.Forms;

namespace FeiqLight
{
    public static class Theme
    {
        public static Color Blue = Color.FromArgb(51, 144, 236);
        public static Color Sky = Color.FromArgb(230, 241, 252);
        public static Color Ice = Color.FromArgb(241, 244, 247);
        public static Color Line = Color.FromArgb(231, 236, 240);
        public static Color Ink = Color.FromArgb(23, 33, 43);
        public static Color Muted = Color.FromArgb(115, 131, 146);
        public static Color Wallpaper = Color.FromArgb(209, 223, 245);
        public static Color Surface = Color.White;
        // 派生角色：发出气泡、悬停底色、危险操作与覆盖滚动条，均随主题统一换算，不在页面里另造颜色。
        public static Color Outgoing = Color.FromArgb(224, 238, 252);
        public static Color Hover = Color.FromArgb(243, 245, 246);
        public static Color Danger = Color.FromArgb(225, 62, 62);
        public static Color ScrollThumb = Color.FromArgb(23, 33, 43);
        public static Color Online = Color.FromArgb(60, 179, 79);
        public static Color SurfaceContainerLow = Color.FromArgb(247, 249, 252);
        public static Color SurfaceContainerHigh = Color.FromArgb(232, 237, 242);
        public static Color Canvas = Color.FromArgb(234, 239, 244);
        public static Color OutlineVariant = Color.FromArgb(223, 229, 235);
        public static Color OnPrimaryContainer = Color.FromArgb(16, 88, 158);
        public static Color DangerSurface = Color.FromArgb(252, 236, 236);
        public static Color DangerInk = Color.FromArgb(168, 34, 34);
        public static Color[] WallpaperColors = { Color.FromArgb(214, 233, 250), Color.FromArgb(198, 214, 246), Color.FromArgb(203, 229, 238), Color.FromArgb(219, 214, 245) };
        public static bool Dark { get; private set; }
        public static bool SystemDark {
            get {
                try { using(Microsoft.Win32.RegistryKey key = Microsoft.Win32.Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Themes\Personalize")) {
                    object value = key == null ? null : key.GetValue("AppsUseLightTheme"); if(value is int) return (int)value == 0;
                } }
                catch(System.Security.SecurityException) { }
                catch(UnauthorizedAccessException) { }
                return SystemColors.Window.GetBrightness() < .5F;
            }
        }
        public static string AccentKey { get; private set; }
        // 主题版本号：缓存（壁纸、头像）比对它即可得知配色已变化。
        public static int Version { get; private set; }
        public const int ControlRadius = 10;
        public const int BubbleRadius = 15;
        // 字段初值只是占位；启动即按默认浅色经典蓝换算全部角色，避免与 Configure 的结果漂移。
        static Theme() { Configure(false, "blue"); }
        public static string NormalizeAccent(string accent)
        {
            return accent == "green" || accent == "purple" || accent == "amber" || accent == "rose" || accent == "slate" ? accent : "blue";
        }
        internal static string[] PaletteHex(bool dark, string accent)
        {
            switch (NormalizeAccent(accent))
            {
                case "green": return dark ? new[]{"#2CB385","#14221D","#E2F1E8","#8FAE9F","#1E3129","#29423A","#0F241C","#16382B","#0E2A21","#1B3A31"} : new[]{"#229974","#F7FBF8","#1D3328","#5E7368","#EAF2EC","#DCE8DF","#DAECCE","#BEDEBE","#E2EAC8","#C8E2CD"};
                case "purple": return dark ? new[]{"#9A78E6","#211B2E","#EEE7F6","#A897BA","#2D253D","#3A3050","#1C1330","#2D1E47","#25162F","#2A2045"} : new[]{"#8B67D7","#FCF9FD","#33263D","#6E6478","#F2EBF6","#E7DDEC","#ECDEF6","#D7CCF2","#F2E0EC","#DED6F4"};
                case "amber": return dark ? new[]{"#DD8014","#221B15","#F5EDE3","#B3A18E","#2E241C","#3D3025","#24180F","#362313","#2B1B15","#322418"} : new[]{"#D97706","#FFFDF9","#2D2216","#786958","#F8F1E6","#EDE1CF","#FCECD2","#F6DBB8","#FBE8DC","#F3DFC1"};
                case "rose": return dark ? new[]{"#E25B84","#24181E","#F6EAEF","#B393A0","#312129","#422C37","#24111B","#38192A","#2B1522","#351E30"} : new[]{"#E0537C","#FFF9FB","#341F27","#7D616B","#FAECF1","#F0DCE3","#FCE0EA","#F3D3E6","#FDE4DF","#EED5EB"};
                case "slate": return dark ? new[]{"#5F7E9E","#181C21","#EAEEF2","#939FAB","#222830","#2F3742","#12161B","#1B222C","#161B22","#1F2530"} : new[]{"#4B647D","#FAFBFD","#1E252D","#64707D","#EDF1F5","#DFE5EC","#DFE6EE","#D2DCE7","#E5EAEF","#D8DFE8"};
                default: return dark ? new[]{"#3390EC","#17212B","#E9EEF3","#8A9AAB","#22303D","#2B3A48","#0E1A28","#16294A","#0C1F2B","#1C2141"} : new[]{"#3390EC","#FFFFFF","#17212B","#64727F","#F1F4F7","#E7ECF0","#D6E9FA","#C6D6F6","#CBE5EE","#DBD6F5"};
            }
        }
        public static void Configure(bool dark,string accent)
        {
            Dark=dark; AccentKey=NormalizeAccent(accent); Version++;
            string[] palette=PaletteHex(dark,AccentKey);
            Blue=Hex(palette[0]);Surface=Hex(palette[1]);Ink=Hex(palette[2]);Muted=Hex(palette[3]);Ice=Hex(palette[4]);Line=Hex(palette[5]);
            WallpaperColors=new[]{Hex(palette[6]),Hex(palette[7]),Hex(palette[8]),Hex(palette[9])};
            Wallpaper=Color.FromArgb((WallpaperColors[0].R+WallpaperColors[1].R+WallpaperColors[2].R+WallpaperColors[3].R)/4,(WallpaperColors[0].G+WallpaperColors[1].G+WallpaperColors[2].G+WallpaperColors[3].G)/4,(WallpaperColors[0].B+WallpaperColors[1].B+WallpaperColors[2].B+WallpaperColors[3].B)/4);
            Sky=Blend(Blue,Surface,dark?.30F:.17F);
            Outgoing=OutgoingFor(Blue,Surface,Line,dark);
            Hover=Blend(Ink,Surface,dark?.08F:.05F);
            Danger=dark?Color.FromArgb(255,110,110):Color.FromArgb(225,62,62);
            ScrollThumb=dark?Color.FromArgb(200,210,220):Color.FromArgb(40,50,60);
            Online=dark?Color.FromArgb(88,196,104):Color.FromArgb(60,179,79);
            SurfaceContainerLow=dark?Blend(Ice,Surface,.46F):Blend(Ice,Surface,.52F);
            SurfaceContainerHigh=dark?Blend(Ink,Line,.08F):Blend(Line,Surface,.78F);
            Canvas=dark?Blend(Color.Black,Surface,.28F):Blend(Ice,Surface,.70F);
            OutlineVariant=dark?Blend(Ink,Line,.10F):Blend(Ink,Line,.04F);
            OnPrimaryContainer=dark?Blend(Color.White,Blue,.32F):Blend(Ink,Blue,.58F);
            DangerSurface=Blend(Danger,Surface,dark?.18F:.09F);
            DangerInk=dark?Blend(Color.White,Danger,.28F):Blend(Ink,Danger,.72F);
        }
        internal static Color Hex(string value) { return ColorTranslator.FromHtml(value); }
        public static Color Blend(Color foreground, Color background, float amount)
        {
            return Color.FromArgb((int)(foreground.R*amount+background.R*(1-amount)),(int)(foreground.G*amount+background.G*(1-amount)),(int)(foreground.B*amount+background.B*(1-amount)));
        }
        internal static Color OutgoingFor(Color blue, Color surface, Color line, bool dark)
        {
            return dark ? Blend(blue, line, .29F) : Blend(blue, surface, .15F);
        }
        // 发出气泡上的时间与状态：与强调色同色系，夜间克制明度让对钩更清晰。
        public static Color OutgoingMeta
        {
            get { return Dark ? Blend(Blend(Blue, Ink, .45F), Outgoing, .76F) : Blend(Blue, Ink, .62F); }
        }
        public static Color Link { get { return Dark?Blend(Color.White,Blue,.28F):Blue; } }
        // 日期胶囊等服务提示：取壁纸平均色压暗，浅底深底都能衬白字。
        public static Color ServiceFill { get { return Color.FromArgb(Dark?150:165,Blend(Color.Black,Wallpaper,Dark?.45F:.42F)); } }
        public static void Change(bool dark,string accent)
        {
            Color[] old={Blue,Surface,Ink,Muted,Ice,Line,Wallpaper,Sky,Outgoing,Hover,SurfaceContainerLow,SurfaceContainerHigh,Canvas,OutlineVariant,DangerSurface,Danger,OnPrimaryContainer,DangerInk};Configure(dark,accent);
            Color[] next={Blue,Surface,Ink,Muted,Ice,Line,Wallpaper,Sky,Outgoing,Hover,SurfaceContainerLow,SurfaceContainerHigh,Canvas,OutlineVariant,DangerSurface,Danger,OnPrimaryContainer,DangerInk};
            foreach(Form form in Application.OpenForms) if(!form.IsDisposed) Recolor(form,old,next);
            Action handler=Changed;if(handler!=null)handler();
        }
        public static event Action Changed;
        private static void Recolor(Control control,Color[] old,Color[] next)
        {
            // 背景与前景分表换算：深浅主题的 Surface 与 Ink 可能同值（如 #17212B），
            // 若共用一张表，前景会被误当成背景角色，切换后出现白字白底。
            Color back=control.BackColor,fore=control.ForeColor;
            if(back.ToArgb()==old[0].ToArgb())control.BackColor=next[0];
            else if(back.ToArgb()==old[1].ToArgb())control.BackColor=next[1];
            else for(int i=4;i<=15;i++)if(back.ToArgb()==old[i].ToArgb()){control.BackColor=next[i];break;}
            if(fore.ToArgb()==old[2].ToArgb())control.ForeColor=next[2];
            else if(fore.ToArgb()==old[3].ToArgb())control.ForeColor=next[3];
            else if(fore.ToArgb()==old[0].ToArgb())control.ForeColor=next[0];
            else for(int i=15;i<old.Length;i++)if(fore.ToArgb()==old[i].ToArgb()){control.ForeColor=next[i];break;}
            RoundedPanel panel=control as RoundedPanel;
            if(panel!=null)
            {
                Color fill=panel.Fill,border=panel.Border;
                if(!fill.IsEmpty)for(int i=0;i<old.Length;i++)if(fill.ToArgb()==old[i].ToArgb()){panel.Fill=next[i];break;}
                if(!border.IsEmpty)for(int i=0;i<old.Length;i++)if(border.ToArgb()==old[i].ToArgb()){panel.Border=next[i];break;}
            }
            RoundedButton rounded=control as RoundedButton;
            if(rounded!=null)
            {
                Color buttonBorder=rounded.Border,hoverBack=rounded.HoverBack,hoverFore=rounded.HoverFore;
                if(!buttonBorder.IsEmpty)for(int i=0;i<old.Length;i++)if(buttonBorder.ToArgb()==old[i].ToArgb()){rounded.Border=next[i];break;}
                if(!hoverBack.IsEmpty)for(int i=0;i<old.Length;i++)if(hoverBack.ToArgb()==old[i].ToArgb()){rounded.HoverBack=next[i];break;}
                // 系统红底关闭键使用固定白字，不能把它当作浅色主题的白色 Surface 换算。
                if(!hoverFore.IsEmpty&&hoverBack.ToArgb()!=Color.FromArgb(232,17,35).ToArgb())
                    for(int i=0;i<old.Length;i++)if(hoverFore.ToArgb()==old[i].ToArgb()){rounded.HoverFore=next[i];break;}
            }
            if(control.ContextMenuStrip!=null){control.ContextMenuStrip.BackColor=Surface;control.ContextMenuStrip.ForeColor=Ink;}
            if(control.IsHandleCreated&&(control is TextBoxBase||control is ListBox||(control is ScrollableControl&&((ScrollableControl)control).AutoScroll)))ApplyScrollTheme(control);
            foreach(Control child in control.Controls)Recolor(child,old,next);control.Invalidate();
        }
        public static readonly Color Green = Color.FromArgb(73, 167, 107);
        public static Color SearchHighlight { get { return Blend(Color.FromArgb(244,185,42),Surface,Dark?.42F:.48F); } }
        private static readonly FontFamily SystemUiFamily = ResolveSystemFontFamily();
        private static FontFamily ResolveSystemFontFamily()
        {
            Font system = SystemFonts.MessageBoxFont ?? SystemFonts.DefaultFont;
            if (system != null)
            {
                try { return new FontFamily(system.FontFamily.Name); }
                catch (ArgumentException) { }
                finally { system.Dispose(); }
            }
            return FontFamily.GenericSansSerif;
        }
        public static Font UiFont(
            float size, FontStyle style = FontStyle.Regular, GraphicsUnit unit = GraphicsUnit.Point)
        {
            try
            {
                if (SystemUiFamily.IsStyleAvailable(style)) return new Font(SystemUiFamily, size, style, unit);
                if (SystemUiFamily.IsStyleAvailable(FontStyle.Regular))
                {
                    return new Font(SystemUiFamily, size, FontStyle.Regular, unit);
                }
            }
            catch (ArgumentException) { }
            return new Font(FontFamily.GenericSansSerif, size, FontStyle.Regular, unit);
        }
        public static readonly Font Body = UiFont(9F);
        public static readonly Font Title = UiFont(12F, FontStyle.Bold);
        public static readonly Font Section = UiFont(9F, FontStyle.Bold);
        public static readonly Font Strong = UiFont(10F, FontStyle.Bold);
        public static readonly Font Small = UiFont(8F);
        public static readonly Icon AppIcon = MakeIcon();
        // 托盘按系统小图标尺寸从同一 ICO 取图（100% 为 16、125% 为 20），不让 Shell 把 32 像素图标缩小发虚。
        public static readonly Icon TrayIcon = new Icon(AppIcon, SystemInformation.SmallIconSize);
        public static void Apply(Form form)
        {
            form.Font = Body; form.ForeColor = Ink; form.BackColor = Theme.Surface; form.Icon = AppIcon;
            form.AutoScaleMode = AutoScaleMode.Dpi;
            form.AutoScaleDimensions = new SizeF(96, 96);
        }
        public static Button Button(string text, EventHandler click, bool primary)
        {
            Button button = new RoundedButton { Text = text, Font = Body, AutoSize = false, Size = new Size(88, 36), MinimumSize = new Size(32, 30), FlatStyle = FlatStyle.Flat, BackColor = primary ? Blue : Ice, ForeColor = primary ? Color.White : Ink, Cursor = Cursors.Hand, Margin = new Padding(4) };
            button.FlatAppearance.BorderColor = primary ? Blue : Line;
            button.FlatAppearance.BorderSize = 0;
            if (click != null) button.Click += click;
            return button;
        }
        public static Button IconButton(string icon, string label, EventHandler click, bool primary)
        {
            RoundedButton button = (RoundedButton)Button(label, click, primary); button.Glyph = icon; button.AccessibleName = label; button.Size = new Size(40, 40); button.BackColor = primary ? Blue : Surface; button.ForeColor = primary ? Color.White : Muted; button.Radius = primary ? 20 : ControlRadius; return button;
        }
        private static readonly ModernMenuRenderer menuRenderer = new ModernMenuRenderer();
        public static ContextMenuStrip Menu(int minimumWidth = 200)
        {
            ContextMenuStrip menu=new ContextMenuStrip { Renderer = menuRenderer, ForeColor=Ink, Font = Body, ShowImageMargin = true, Padding = new Padding(6), BackColor = Theme.Surface, DropShadowEnabled=true };
            menu.Opening+=delegate { StyleMenu(menu, minimumWidth); }; PrepareDropDown(menu); return menu;
        }
        // 弹层淡入并请求 Windows 11 圆角；旧系统忽略圆角属性，仍保留阴影与描边。
        internal static void PrepareDropDown(ToolStripDropDown menu)
        {
            if(menu.Tag as string=="feiq-prepared")return; if(menu.Tag==null)menu.Tag="feiq-prepared";
            menu.HandleCreated+=delegate{RoundWindow(menu.Handle,3);};
            double start=0;Func<bool> fade=delegate{
                if(menu.IsDisposed)return false;double t=Motion.Progress(start,85);
                if(!menu.Visible){menu.Opacity=1;return false;}
                menu.Opacity=t>=1?1:.55+.45*Motion.EaseOut(t);return t<1;
            };
            menu.Opening+=delegate{if(Motion.Enabled)menu.Opacity=.55;};
            menu.Opened+=delegate{start=Motion.Now;if(Motion.Enabled)Motion.Run(fade);else menu.Opacity=1;};
            menu.Closed+=delegate{menu.Opacity=1;};
        }
        // Opening 时统一配色与尺寸；托盘菜单在 Opening 之前就按当前尺寸定位，需在创建后先调用一次。
        internal static void StyleMenu(ToolStripDropDown menu, int minimumWidth = 200)
        {
            menu.BackColor=Surface; menu.ForeColor=Ink; menu.Font=Body;
            // 与渲染器同取实际绘制 DPI：未启用每监视器 DPI 时 DeviceDpi 恒为 96，125% 下会比绘制的图标栏和文字窄一截。
            float scale;
            int content = 0;
            using (Graphics screen = Graphics.FromHwnd(IntPtr.Zero))
            {
                scale = screen.DpiX / 96F;
                var textFlags = TextFormatFlags.SingleLine;
                foreach (ToolStripItem item in menu.Items)
                {
                    if (item.Tag as string == "theme-modes")
                    {
                        item.Padding = Padding.Empty;
                        // WinForms 给托管控件额外预留了图标栏，抵消它并按普通菜单项计算整行宽度。
                        item.Margin = new Padding(-menu.Padding.Left, 0, 0, 0);
                        item.Width = 1;
                        content = Math.Max(content, (int)(242 * scale));
                        continue;
                    }
                    item.Padding = item is ToolStripSeparator
                        ? new Padding(0, (int)(4 * scale), 0, (int)(4 * scale))
                        : new Padding((int)(10 * scale), (int)(8 * scale), (int)(18 * scale), (int)(8 * scale));
                    item.Margin = Padding.Empty;
                    ToolStripMenuItem child = item as ToolStripMenuItem;
                    if (child != null && child.HasDropDownItems)
                    {
                        child.DropDown.Renderer = menu.Renderer;
                        PrepareDropDown(child.DropDown);
                        StyleMenu(child.DropDown);
                    }
                    // 资料项自绘并省略过长昵称，不参与撑宽；隐藏项也计入，Opening 中切换可见性时宽度不跳。
                    if (child == null || item.Tag as string == "profile") continue;
                    int need = MenuTextLeft(menu, scale)
                        + TextRenderer.MeasureText(screen, child.Text, menu.Font, Size.Empty, textFlags).Width
                        + MenuTrailing(item, scale) + menu.Padding.Right + (int)Math.Ceiling(4 * scale);
                    if (!String.IsNullOrEmpty(child.ShortcutKeyDisplayString))
                    {
                        need += (int)(24 * scale)
                            + TextRenderer.MeasureText(screen, child.ShortcutKeyDisplayString, menu.Font, Size.Empty, textFlags).Width;
                    }
                    content = Math.Max(content, need);
                }
            }
            // 原生下拉菜单只按共享文字区求宽且会把 Padding 改回 (图标栏,2,1,2)，自设的项宽不会撑开窗口。
            // 宽度写回 MinimumSize；短托盘菜单可指定紧凑下限，仍按文字宽度防止裁切。
            int width=Math.Max(Math.Max(menu.MinimumSize.Width,menu.OwnerItem==null?(int)(minimumWidth*scale):0),Math.Max(content,menu.GetPreferredSize(Size.Empty).Width));
            menu.MinimumSize=new Size(width,0);
            // 菜单项从 x=0 开始（图标栏占用的左 Padding 在布局时扣除），只需让出右侧 1 像素边距。
            foreach(ToolStripItem item in menu.Items) {
                int height = 36;
                if (item is ToolStripSeparator) height = 9;
                else if (item.Tag as string == "profile") height = 62;
                else if (item.Tag as string == "theme-modes") height = 42;
                item.AutoSize = false;
                item.Size = new Size(Math.Max((int)(96 * scale), width - menu.Padding.Right), (int)(height * scale));
            }
            // 托管行已包含左右栏。固定实测菜单宽度，避免系统再加一次图标栏和子菜单箭头栏。
            if (menu.Items.ContainsKey("theme-modes"))
            {
                menu.AutoSize = false;
                menu.Size = new Size(width, menu.GetPreferredSize(Size.Empty).Height);
            }
        }
        // 自绘菜单的横向排布：正文从图标栏后开始，右侧依次让出快捷键、子菜单箭头或开关；测宽与绘制共用。
        internal static int MenuTextLeft(ToolStrip owner,float scale) { ToolStripDropDownMenu menu=owner as ToolStripDropDownMenu; return (int)((menu!=null&&!menu.ShowImageMargin?32:46)*scale); }
        internal static int MenuTrailing(ToolStripItem item,float scale)
        {
            ToolStripMenuItem menuItem=item as ToolStripMenuItem;
            if(item.Tag as string=="switch") return (int)(56*scale);
            return (int)((menuItem!=null&&menuItem.HasDropDownItems?40:16)*scale);
        }
        // 只有会丢弃数据或结束程序的操作标红；收起会话不是破坏性操作。
        public static bool DestructiveMenu(string text)
        {
            return text == "退出" || text == "断开" || text == "撤销设备信任" || text.StartsWith("删除") ||
                text.StartsWith("清空") || text.StartsWith("拒绝") || I18n.DestructiveMenu(text);
        }
        public static string MenuGlyph(string text)
        {
            if(text.Contains("剪贴板"))return "paste";
            if(text.Contains("媒体、文件"))return "folder";
            if(text=="引用回复")return "quote";
            if(text.StartsWith("复制文件路径")) return "link";
            if(text.StartsWith("复制")) return "copy";
            if(text=="剪切") return "cut";
            if(text=="粘贴") return "paste";
            if(text=="撤销") return "undo";
            if (text == "多选" || text == "选择多条消息") return "multi-select";
            if (text == "查看所在会话") return "chat";
            if (text.StartsWith("暂停", StringComparison.Ordinal)) return "pause";
            if (text.StartsWith("继续", StringComparison.Ordinal)) return "play";
            if (text.StartsWith("全选", StringComparison.Ordinal)) return "select";
            if (text == "退出多选") return "close";
            if (text.StartsWith("删除", StringComparison.Ordinal)) return "trash";
            if(text.StartsWith("查看全文")) return "doc";
            if(text.Contains("传输任务")) return "transfer";
            if(text.Contains("临时浏览器")) return "link";
            if(text.Contains("共享文件")) return "folder";
            if(text.Contains("共享与远控")) return "monitor";
            if(text.Contains("控制 Android 手机")) return "monitor";
            if(text.Contains("目录") || text.Contains("位置")) return "folder";
            if(text.StartsWith("打开方式")) return "apps";
            if(text=="打开文件") return "open";
            if(text=="打开") return "chat";
            if(text.Contains("转发")) return "forward";
            if(text=="检查更新" || text.Contains("刷新") || text.Contains("重发") || text.Contains("重新发送")) return "refresh";
            if(text=="发送文件") return "clip";
            if(text.StartsWith("发送文件夹",StringComparison.Ordinal))return "folder";
            if(text.StartsWith("接收")) return "download";
            if(text.Contains("备注")) return "edit";
            if(text.Contains("已移除")) return "people";
            if(text.Contains("添加联系人")) return "user-plus";
            if(text.Contains("管理会话") || text.Contains("联系人")) return text.StartsWith("删除")?"trash":"person";
            if(text.StartsWith("清空")) return "eraser";
            if(text.Contains("外观设置")) return "palette";
            if(text.Contains("字号")) return "type";
            if(text.Contains("聊天记录")) return "history";
            if(text.Contains("夜间")) return "moon";
            if(text.Contains("设置")) return "settings";
            if(text.Contains("置顶")) return "pin";
            if(text=="关于") return "info";
            if(text=="退出") return "power";
            if(text.Contains("添加")) return "plus";
            if (text.StartsWith("取消") || text.StartsWith("停止") || text.Contains("关闭")) return "close";
            if (text == "断开" || text == "撤销设备信任" || text.StartsWith("拒绝", StringComparison.Ordinal)) return "close";
            if(text.Contains("记录") || text == "关联旧会话") return "history";
            // 数值和未知菜单项不使用省略号冒充语义图标。
            return I18n.MenuGlyph(text);
        }
        public static void AttachEditMenu(TextBoxBase input, Action pasteOverride = null)
        {
            ContextMenuStrip menu = Menu();
            ToolStripMenuItem undo = new ToolStripMenuItem(I18n.T("撤销"), null, delegate { input.Undo(); }) { ShortcutKeyDisplayString = "Ctrl+Z" };
            ToolStripMenuItem cut = new ToolStripMenuItem(I18n.T("剪切"), null, delegate { ClipboardAction(input.Cut); }) { ShortcutKeyDisplayString = "Ctrl+X" };
            ToolStripMenuItem copy = new ToolStripMenuItem(I18n.T("复制"), null, delegate { ClipboardAction(input.Copy); }) { ShortcutKeyDisplayString = "Ctrl+C" };
            ToolStripMenuItem paste = new ToolStripMenuItem(I18n.T("粘贴"), null, delegate { if (pasteOverride != null) pasteOverride(); else PasteText(input); }) { ShortcutKeyDisplayString = "Ctrl+V" };
            ToolStripMenuItem delete = new ToolStripMenuItem(I18n.T("删除"), null, delegate { input.SelectedText = ""; });
            ToolStripMenuItem all = new ToolStripMenuItem(I18n.T("全选"), null, delegate { input.SelectAll(); }) { ShortcutKeyDisplayString = "Ctrl+A" };
            menu.Items.Add(undo); menu.Items.Add(new ToolStripSeparator()); menu.Items.AddRange(new ToolStripItem[] { cut, copy, paste, delete }); menu.Items.Add(new ToolStripSeparator()); menu.Items.Add(all);
            menu.Opening += delegate
            {
                undo.Text = I18n.T("撤销"); cut.Text = I18n.T("剪切"); copy.Text = I18n.T("复制");
                paste.Text = I18n.T("粘贴"); delete.Text = I18n.T("删除"); all.Text = I18n.T("全选");
                undo.Enabled = !input.ReadOnly && input.CanUndo; cut.Enabled = delete.Enabled = !input.ReadOnly && input.SelectionLength > 0;
                copy.Enabled = input.SelectionLength > 0; all.Enabled = input.TextLength > 0; paste.Enabled = false;
                ClipboardAction(delegate { paste.Enabled = !input.ReadOnly && (Clipboard.ContainsText() || (pasteOverride != null && Clipboard.ContainsImage())); });
            };
            StyleMenu(menu); menu.PerformLayout();
            input.ContextMenuStrip = menu; input.Disposed += delegate { menu.Dispose(); };
        }
        private static void ClipboardAction(Action action)
        {
            try { action(); } catch (System.Runtime.InteropServices.ExternalException) { System.Media.SystemSounds.Beep.Play(); }
        }
        public static void PasteText(TextBoxBase input)
        {
            if (input.ReadOnly) return;
            ClipboardAction(delegate
            {
                if (!Clipboard.ContainsText()) return;
                string text = MessageText.NormalizeLineBreaks(Clipboard.GetText());
                if (!input.Multiline) text = text.Replace('\n', ' ');
                int available = Math.Max(0, input.MaxLength - input.TextLength + input.SelectionLength);
                int count = Math.Min(text.Length, available);
                if (count > 0 && count < text.Length && Char.IsHighSurrogate(text[count - 1])) count--;
                if (count > 0) input.SelectedText = text.Substring(0, count);
            });
        }
        public static void Glyph(Graphics g, string name, Rectangle bounds, Color color) { Glyph(g, name, (RectangleF)bounds, color); }
        // 24 单位网格的线性图标：统一 1.8 线宽、圆头圆角，缩放到任意尺寸仍保持同一视觉重量。
        public static void Glyph(Graphics g, string name, RectangleF bounds, Color color)
        {
            if (String.IsNullOrEmpty(name) || bounds.Width <= 0 || bounds.Height <= 0) return;
            GraphicsState old = g.Save(); g.SmoothingMode = SmoothingMode.AntiAlias; g.PixelOffsetMode = PixelOffsetMode.HighQuality;
            float size = Math.Min(bounds.Width, bounds.Height); g.TranslateTransform(bounds.X + (bounds.Width - size) / 2, bounds.Y + (bounds.Height - size) / 2); g.ScaleTransform(size / 24F, size / 24F);
            using (Pen p = new Pen(color, 1.8F) { StartCap = LineCap.Round, EndCap = LineCap.Round, LineJoin = LineJoin.Round })
            using (SolidBrush b = new SolidBrush(color))
            {
                switch (name)
                {
                    case "theme-auto":
                        g.DrawEllipse(p, 3.5F, 3.5F, 17, 17);
                        g.FillPie(b, 3.5F, 3.5F, 17, 17, -90, 180);
                        break;
                    case "menu": g.DrawLine(p, 4.5F, 7, 19.5F, 7); g.DrawLine(p, 4.5F, 12, 19.5F, 12); g.DrawLine(p, 4.5F, 17, 19.5F, 17); break;
                    case "more": foreach (float y in new[] { 5.5F, 12F, 18.5F }) g.FillEllipse(b, 10.2F, y - 1.8F, 3.6F, 3.6F); break;
                    case "plus": g.DrawLine(p, 12, 5, 12, 19); g.DrawLine(p, 5, 12, 19, 12); break;
                    case "close": g.DrawLine(p, 6.5F, 6.5F, 17.5F, 17.5F); g.DrawLine(p, 17.5F, 6.5F, 6.5F, 17.5F); break;
                    case "pause":
                        using (var left = RoundedF(new RectangleF(5.5F, 4.5F, 4.5F, 15), 1.5F)) g.FillPath(b, left);
                        using (var right = RoundedF(new RectangleF(14, 4.5F, 4.5F, 15), 1.5F)) g.FillPath(b, right);
                        break;
                    case "min": using (Pen thin = new Pen(color, 1.2F)) g.DrawLine(thin, 6.5F, 12.5F, 17.5F, 12.5F); break;
                    case "max": using (Pen thin = new Pen(color, 1.2F)) using (GraphicsPath path = RoundedF(new RectangleF(6.5F, 6.5F, 11, 11), 1.5F)) g.DrawPath(thin, path); break;
                    case "code": g.DrawLines(p, new[] { new PointF(8, 7), new PointF(3, 12), new PointF(8, 17) }); g.DrawLines(p, new[] { new PointF(16, 7), new PointF(21, 12), new PointF(16, 17) }); g.DrawLine(p, 13.5F, 5, 10.5F, 19); break;
                    case "search": g.DrawEllipse(p, 4, 4, 12.5F, 12.5F); g.DrawLine(p, 14.8F, 14.8F, 20, 20); break;
                    case "send-right":
                        g.FillPolygon(b, new[] { new PointF(3, 4), new PointF(21, 12), new PointF(3, 20), new PointF(3, 13.6F), new PointF(13.5F, 12), new PointF(3, 10.4F) }); break;
                    case "send":
                        using (GraphicsPath plane = new GraphicsPath())
                        {
                            plane.AddPolygon(new[] { new PointF(3.2F, 11.4F), new PointF(20.8F, 3.6F), new PointF(14F, 20.8F), new PointF(11.1F, 13.6F) });
                            g.FillPath(b, plane); using (Pen join = new Pen(color, 1.4F) { LineJoin = LineJoin.Round }) g.DrawPath(join, plane);
                        }
                        break;
                    case "smile": g.DrawEllipse(p, 3, 3, 18, 18); g.FillEllipse(b, 8.1F, 8.6F, 2.2F, 2.6F); g.FillEllipse(b, 13.7F, 8.6F, 2.2F, 2.6F); g.DrawArc(p, 7.6F, 8.4F, 8.8F, 8.2F, 25, 130); break;
                    case "paperclip":
                        using (var wire = new GraphicsPath())
                        {
                            wire.AddLine(21, 10, 11, 20);
                            wire.AddBezier(11, 20, 8.9F, 22.1F, 5.7F, 22.1F, 3.7F, 20.1F);
                            wire.AddBezier(3.7F, 20.1F, 1.7F, 18.1F, 1.8F, 14.9F, 3.9F, 12.8F);
                            wire.AddLine(3.9F, 12.8F, 13.5F, 3.2F);
                            wire.AddBezier(13.5F, 3.2F, 17, -.3F, 22.1F, 4.8F, 18.6F, 8.3F);
                            wire.AddLine(18.6F, 8.3F, 9.3F, 17.6F);
                            wire.AddBezier(9.3F, 17.6F, 7.5F, 19.4F, 4.9F, 16.8F, 6.7F, 15);
                            wire.AddLine(6.7F, 15, 15.8F, 5.9F);
                            g.DrawPath(p, wire);
                        }
                        break;
                    case "clip":
                        g.TranslateTransform(12, 12); g.RotateTransform(45); g.TranslateTransform(-12, -12);
                        using (GraphicsPath clip = new GraphicsPath())
                        {
                            clip.AddLine(15, 8, 15, 16.5F); clip.AddArc(9, 13.5F, 6, 6, 0, 180); clip.AddLine(9, 16.5F, 9, 6.5F); clip.AddArc(9, 4.5F, 4, 4, 180, 180); clip.AddLine(13, 6.5F, 13, 15.5F);
                            g.DrawPath(p, clip);
                        }
                        break;
                    case "refresh": g.DrawArc(p, 4.5F, 4.5F, 15, 15, 35, 285); g.DrawLines(p, new[] { new PointF(19.6F, 4.4F), new PointF(19.4F, 8.9F), new PointF(15F, 8.6F) }); break;
                    case "file-transfer":
                        g.DrawLines(p, new[] { new PointF(6, 10), new PointF(6, 3), new PointF(14, 3),
                            new PointF(20, 9), new PointF(20, 21), new PointF(6, 21), new PointF(6, 18) });
                        g.DrawLines(p, new[] { new PointF(14, 3), new PointF(14, 9), new PointF(20, 9) });
                        g.DrawLine(p, 2, 14, 13, 14);
                        g.DrawLines(p, new[] { new PointF(10, 11), new PointF(13, 14), new PointF(10, 17) });
                        break;
                    case "filter":
                        g.DrawPolygon(p, new[] { new PointF(3, 4), new PointF(21, 4), new PointF(14, 13),
                            new PointF(14, 18), new PointF(10, 21), new PointF(10, 13) });
                        break;
                    case "list":
                        foreach (int y in new[] { 6, 12, 18 })
                        {
                            g.FillEllipse(b, 3, y - 1.3F, 2.6F, 2.6F);
                            g.DrawLine(p, 9, y, 21, y);
                        }
                        break;
                    case "transfer":
                        g.DrawLine(p, 4, 7, 20, 7); g.DrawLines(p, new[] { new PointF(16, 3), new PointF(20, 7), new PointF(16, 11) });
                        g.DrawLine(p, 20, 17, 4, 17); g.DrawLines(p, new[] { new PointF(8, 13), new PointF(4, 17), new PointF(8, 21) }); break;
                    case "file": g.DrawLines(p, new[] { new PointF(13.5F, 3), new PointF(7, 3), new PointF(5.5F, 4.5F), new PointF(5.5F, 19.5F), new PointF(7, 21), new PointF(17, 21), new PointF(18.5F, 19.5F), new PointF(18.5F, 8), new PointF(13.5F, 3), new PointF(13.5F, 8), new PointF(18.5F, 8) }); break;
                    case "doc": g.DrawLine(p, 5, 6, 19, 6); g.DrawLine(p, 5, 10, 19, 10); g.DrawLine(p, 5, 14, 19, 14); g.DrawLine(p, 5, 18, 13, 18); break;
                    case "copy": using (GraphicsPath front = RoundedF(new RectangleF(8.5F, 8.5F, 11.5F, 12.5F), 2.2F)) g.DrawPath(p, front); g.DrawLines(p, new[] { new PointF(15.5F, 5), new PointF(15.5F, 4.8F), new PointF(14, 3.3F), new PointF(5.5F, 3.3F), new PointF(4, 4.8F), new PointF(4, 14.5F), new PointF(5.5F, 16), new PointF(5.8F, 16) }); break;
                    case "quote":
                        foreach(float x in new[]{4F,13F}){g.DrawRectangle(p,x,5,6,6);g.DrawBezier(p,x+6,11,x+6,16,x+3,18,x,18);} break;
                    case "multi-select": g.DrawEllipse(p,3,3,18,18);g.DrawLines(p,new[]{new PointF(7,12),new PointF(10.5F,15.5F),new PointF(17,8.5F)});break;
                    case "file-delete": g.DrawLines(p,new[]{new PointF(13,3),new PointF(5,3),new PointF(5,21),new PointF(19,21),new PointF(19,9),new PointF(13,3),new PointF(13,9),new PointF(19,9)});g.DrawLine(p,9,12,15,18);g.DrawLine(p,9,18,15,12);break;
                    case "cut": g.DrawEllipse(p, 3.5F, 14, 6, 6); g.DrawEllipse(p, 14.5F, 14, 6, 6); g.DrawLine(p, 8.2F, 15.2F, 18.5F, 3.5F); g.DrawLine(p, 15.8F, 15.2F, 5.5F, 3.5F); break;
                    case "paste": using (GraphicsPath board = RoundedF(new RectangleF(5, 5, 14, 16.5F), 2)) g.DrawPath(p, board); using (GraphicsPath clip = RoundedF(new RectangleF(9, 2.8F, 6, 4.2F), 1.2F)) g.DrawPath(p, clip); g.DrawLine(p, 9, 12, 15, 12); g.DrawLine(p, 9, 16, 15, 16); break;
                    case "undo": g.DrawArc(p, 5.5F, 7.5F, 14, 12.5F, 205, 285); g.DrawLines(p, new[] { new PointF(4, 4.5F), new PointF(4.3F, 10), new PointF(9.6F, 9.6F) }); break;
                    case "select": using (GraphicsPath frame = RoundedF(new RectangleF(3.5F, 3.5F, 17, 17), 3)) g.DrawPath(p, frame); g.DrawLine(p, 7.5F, 8.5F, 16.5F, 8.5F); g.DrawLine(p, 7.5F, 12, 16.5F, 12); g.DrawLine(p, 7.5F, 15.5F, 13, 15.5F); break;
                    case "folder": using (GraphicsPath folder = new GraphicsPath()) { folder.AddLines(new[] { new PointF(3.5F, 18), new PointF(3.5F, 6.5F), new PointF(5, 5), new PointF(9.2F, 5), new PointF(11.2F, 7.5F), new PointF(19, 7.5F), new PointF(20.5F, 9), new PointF(20.5F, 18), new PointF(19, 19.5F), new PointF(5, 19.5F) }); folder.CloseFigure(); g.DrawPath(p, folder); } break;
                    case "settings":
                        using (GraphicsPath gear = new GraphicsPath())
                        {
                            List<PointF> points = new List<PointF>();
                            for (int k = 0; k < 8; k++) { double a = k * 45; points.Add(Polar(9.2, a - 9.5)); points.Add(Polar(9.2, a + 9.5)); points.Add(Polar(7, a + 17)); points.Add(Polar(7, a + 28)); }
                            gear.AddPolygon(points.ToArray()); g.DrawPath(p, gear); g.DrawEllipse(p, 9, 9, 6, 6);
                        }
                        break;
                    case "history": g.DrawArc(p, 3.8F, 3.8F, 16.4F, 16.4F, 215, 300); g.DrawLines(p, new[] { new PointF(3.2F, 4.2F), new PointF(4.6F, 8.7F), new PointF(9F, 7.4F) }); g.DrawLines(p, new[] { new PointF(12, 7.5F), new PointF(12, 12), new PointF(15, 13.8F) }); break;
                    case "clock": g.DrawEllipse(p, 3.5F, 3.5F, 17, 17); g.DrawLines(p, new[] { new PointF(12, 7.5F), new PointF(12, 12), new PointF(15, 13.8F) }); break;
                    case "person": g.DrawEllipse(p, 8.3F, 3.5F, 7.4F, 7.4F); using (GraphicsPath body = new GraphicsPath()) { body.AddBezier(4.5F, 20.5F, 4.5F, 15.6F, 8, 13.8F, 12, 13.8F); body.AddBezier(12, 13.8F, 16, 13.8F, 19.5F, 15.6F, 19.5F, 20.5F); g.DrawPath(p, body); } break;
                    case "people": g.DrawEllipse(p, 5, 4.5F, 6.5F, 6.5F); g.DrawBezier(p, 2.5F, 19.5F, 2.5F, 15.2F, 5, 13.6F, 8.2F, 13.6F); g.DrawBezier(p, 8.2F, 13.6F, 11.4F, 13.6F, 14, 15.2F, 14, 19.5F); g.DrawArc(p, 13.5F, 5, 5.5F, 5.5F, 250, 230); g.DrawBezier(p, 16.5F, 13.7F, 19.2F, 14, 21.5F, 15.6F, 21.5F, 19.5F); break;
                    case "user-plus": g.DrawEllipse(p, 5.3F, 3.5F, 7.4F, 7.4F); g.DrawBezier(p, 1.8F, 20.5F, 1.8F, 15.6F, 5.2F, 13.8F, 9, 13.8F); g.DrawBezier(p, 9, 13.8F, 12.8F, 13.8F, 16.2F, 15.6F, 16.2F, 20.5F); g.DrawLine(p, 19, 6, 19, 12); g.DrawLine(p, 16, 9, 22, 9); break;
                    case "type": g.DrawLines(p, new[] { new PointF(3, 19), new PointF(8.5F, 5), new PointF(14, 19) }); g.DrawLine(p, 5, 14.5F, 12, 14.5F); g.DrawLine(p, 16.5F, 10, 22, 10); g.DrawLine(p, 19.25F, 10, 19.25F, 19); break;
                    case "palette":
                        using (GraphicsPath pal = new GraphicsPath()) { pal.AddArc(3, 3, 18, 18, 75, 285); pal.AddBezier(21, 12, 21, 15.5F, 16.5F, 14.5F, 15.5F, 17); pal.AddBezier(15.5F, 17, 14.7F, 19.5F, 15.2F, 21, 13.4F, 20.9F); g.DrawPath(p, pal); }
                        g.FillEllipse(b, 6.6F, 10.4F, 2.6F, 2.6F); g.FillEllipse(b, 8.8F, 6, 2.6F, 2.6F); g.FillEllipse(b, 13.6F, 6, 2.6F, 2.6F); break;
                    case "inbox":
                    case "download": g.DrawLine(p, 12, 4, 12, 14.5F); g.DrawLines(p, new[] { new PointF(8, 10.5F), new PointF(12, 14.5F), new PointF(16, 10.5F) }); g.DrawLines(p, new[] { new PointF(4, 14.5F), new PointF(4, 18.5F), new PointF(5.5F, 20), new PointF(18.5F, 20), new PointF(20, 18.5F), new PointF(20, 14.5F) }); break;
                    case "pin": g.DrawLines(p, new[] { new PointF(9, 3.5F), new PointF(15, 3.5F), new PointF(14.2F, 9.6F), new PointF(17.5F, 13.6F), new PointF(6.5F, 13.6F), new PointF(9.8F, 9.6F), new PointF(9, 3.5F) }); g.DrawLine(p, 12, 13.6F, 12, 20.5F); break;
                    case "info": g.DrawEllipse(p, 3, 3, 18, 18); g.DrawLine(p, 12, 11, 12, 16.5F); g.FillEllipse(b, 10.9F, 6.6F, 2.2F, 2.2F); break;
                    case "alert": using (GraphicsPath tri = new GraphicsPath()) { tri.AddLines(new[] { new PointF(12, 3.8F), new PointF(20.6F, 19.2F), new PointF(3.4F, 19.2F) }); tri.CloseFigure(); g.DrawPath(p, tri); } g.DrawLine(p, 12, 9.2F, 12, 13.6F); g.FillEllipse(b, 10.9F, 15.6F, 2.2F, 2.2F); break;
                    case "shield": using (GraphicsPath sh = new GraphicsPath()) { sh.AddLines(new[] { new PointF(12, 3.2F), new PointF(19.2F, 6.2F), new PointF(19.2F, 11.8F) }); sh.AddBezier(19.2F, 11.8F, 19.2F, 16.2F, 16F, 19.2F, 12, 20.8F); sh.AddBezier(12, 20.8F, 8, 19.2F, 4.8F, 16.2F, 4.8F, 11.8F); sh.AddLines(new[] { new PointF(4.8F, 11.8F), new PointF(4.8F, 6.2F), new PointF(12, 3.2F) }); sh.CloseFigure(); g.DrawPath(p, sh); } g.DrawLines(p, new[] { new PointF(8.8F, 12.2F), new PointF(11.1F, 14.5F), new PointF(15.6F, 9.8F) }); break;
                    case "error": g.FillEllipse(b, 2.5F, 2.5F, 19, 19); using (Pen white = new Pen(Color.White, 2.2F) { StartCap = LineCap.Round, EndCap = LineCap.Round }) g.DrawLine(white, 12, 7, 12, 13); using (SolidBrush white = new SolidBrush(Color.White)) g.FillEllipse(white, 10.8F, 15.4F, 2.4F, 2.4F); break;
                    case "check":
                        using (Pen bold = new Pen(color, 2.4F)
                        {
                            StartCap = LineCap.Round,
                            EndCap = LineCap.Round,
                            LineJoin = LineJoin.Round
                        })
                        {
                            g.DrawLines(
                                bold,
                                new[] { new PointF(4.8F, 12.6F), new PointF(9.8F, 17.6F), new PointF(19.2F, 6.8F) });
                        }
                        break;
                    case "chevron-down": g.DrawLines(p, new[] { new PointF(6, 9.5F), new PointF(12, 15.5F), new PointF(18, 9.5F) }); break;
                    case "chevron-left": g.DrawLines(p, new[] { new PointF(14.5F, 6), new PointF(8.5F, 12), new PointF(14.5F, 18) }); break;
                    case "chevron-right": g.DrawLines(p, new[] { new PointF(9.5F, 6), new PointF(15.5F, 12), new PointF(9.5F, 18) }); break;
                    case "play": using (GraphicsPath tri = new GraphicsPath()) { tri.AddPolygon(new[] { new PointF(8.5F, 5.5F), new PointF(19, 12), new PointF(8.5F, 18.5F) }); g.FillPath(b, tri); using (Pen join = new Pen(color, 1.6F) { LineJoin = LineJoin.Round }) g.DrawPath(join, tri); } break;
                    case "moon": using (GraphicsPath moon = new GraphicsPath()) { moon.AddBezier(20, 14.2F, 18.6F, 18.2F, 15.2F, 20.6F, 11.6F, 20.6F); moon.AddBezier(11.6F, 20.6F, 7, 20.6F, 3.4F, 16.9F, 3.4F, 12.3F); moon.AddBezier(3.4F, 12.3F, 3.4F, 8.5F, 6, 5.2F, 9.7F, 4.2F); moon.AddBezier(9.7F, 4.2F, 8.4F, 10, 13.6F, 16, 20, 14.2F); g.DrawPath(p, moon); } break;
                    case "power": g.DrawArc(p, 4.5F, 4.5F, 15, 15, -55, 290); g.DrawLine(p, 12, 3, 12, 11); break;
                    case "edit": g.DrawLines(p, new[] { new PointF(4, 20), new PointF(4.8F, 15.6F), new PointF(15.4F, 5), new PointF(19, 8.6F), new PointF(8.4F, 19.2F), new PointF(4, 20) }); g.DrawLine(p, 13.2F, 7.2F, 16.8F, 10.8F); break;
                    case "trash": g.DrawLine(p, 4, 6.5F, 20, 6.5F); g.DrawLines(p, new[] { new PointF(9.5F, 6.5F), new PointF(9.5F, 4), new PointF(14.5F, 4), new PointF(14.5F, 6.5F) }); g.DrawLines(p, new[] { new PointF(6, 6.5F), new PointF(7, 19.5F), new PointF(8.4F, 20.8F), new PointF(15.6F, 20.8F), new PointF(17, 19.5F), new PointF(18, 6.5F) }); g.DrawLine(p, 10, 10.5F, 10, 16.5F); g.DrawLine(p, 14, 10.5F, 14, 16.5F); break;
                    case "eraser": g.DrawLines(p, new[] { new PointF(8.6F, 20), new PointF(4.2F, 15.6F), new PointF(14.2F, 5.6F), new PointF(20.2F, 11.6F), new PointF(11.8F, 20), new PointF(20, 20) }); g.DrawLine(p, 9, 10.8F, 15, 16.8F); break;
                    case "forward": using (GraphicsPath arrow = new GraphicsPath()) { arrow.AddBezier(4, 19, 4, 12.5F, 8.5F, 10, 15.5F, 10); g.DrawPath(p, arrow); } g.DrawLines(p, new[] { new PointF(12, 5.5F), new PointF(16.5F, 10), new PointF(12, 14.5F) }); break;
                    case "open": g.DrawLines(p, new[] { new PointF(19, 13.5F), new PointF(19, 18), new PointF(17.5F, 19.5F), new PointF(6.5F, 19.5F), new PointF(5, 18), new PointF(5, 7), new PointF(6.5F, 5.5F), new PointF(10.5F, 5.5F) }); g.DrawLine(p, 11.5F, 12.5F, 19.5F, 4.5F); g.DrawLines(p, new[] { new PointF(14, 4.5F), new PointF(19.5F, 4.5F), new PointF(19.5F, 10) }); break;
                    case "apps": foreach (PointF corner in new[] { new PointF(4, 4), new PointF(13.5F, 4), new PointF(4, 13.5F), new PointF(13.5F, 13.5F) }) using (GraphicsPath tile = RoundedF(new RectangleF(corner.X, corner.Y, 6.5F, 6.5F), 1.6F)) g.DrawPath(p, tile); break;
                    case "link": g.TranslateTransform(12, 12); g.RotateTransform(-45); g.TranslateTransform(-12, -12); using (GraphicsPath a = RoundedF(new RectangleF(2.5F, 8.8F, 10.5F, 6.4F), 3.2F)) g.DrawPath(p, a); using (GraphicsPath c = RoundedF(new RectangleF(11, 8.8F, 10.5F, 6.4F), 3.2F)) g.DrawPath(p, c); break;
                    case "chat": using (GraphicsPath bubble = new GraphicsPath()) { bubble.AddArc(3, 4, 6, 6, 180, 90); bubble.AddArc(15, 4, 6, 6, 270, 90); bubble.AddArc(15, 11.5F, 6, 6, 0, 90); bubble.AddLine(18, 17.5F, 10, 17.5F); bubble.AddLine(10, 17.5F, 6, 21); bubble.AddLine(6, 21, 6, 17.4F); bubble.AddArc(3, 11.5F, 6, 6, 90, 90); bubble.CloseFigure(); g.DrawPath(p, bubble); } break;
                    case "image": using (GraphicsPath frame = RoundedF(new RectangleF(3.5F, 4.5F, 17, 15), 2.5F)) g.DrawPath(p, frame); g.DrawEllipse(p, 7, 8, 3.2F, 3.2F); g.DrawLines(p, new[] { new PointF(4.5F, 17.5F), new PointF(9.5F, 12.8F), new PointF(12.8F, 15.6F), new PointF(15.3F, 13.2F), new PointF(19.6F, 17) }); break;
                    case "bell": using (GraphicsPath bell = new GraphicsPath()) { bell.AddBezier(5.5F, 17, 7, 15, 6.5F, 13, 6.5F, 10.5F); bell.AddBezier(6.5F, 10.5F, 6.5F, 7, 9, 4.5F, 12, 4.5F); bell.AddBezier(12, 4.5F, 15, 4.5F, 17.5F, 7, 17.5F, 10.5F); bell.AddBezier(17.5F, 10.5F, 17.5F, 13, 17, 15, 18.5F, 17); bell.CloseFigure(); g.DrawPath(p, bell); } g.DrawArc(p, 10, 17.5F, 4, 3.5F, 0, 180); break;
                    case "pulse": g.DrawLines(p, new[] { new PointF(2.5F, 12.5F), new PointF(7, 12.5F), new PointF(9.6F, 6), new PointF(14, 18.5F), new PointF(16.4F, 12.5F), new PointF(21.5F, 12.5F) }); break;
                    case "sun": g.DrawEllipse(p, 8, 8, 8, 8); for (int k = 0; k < 8; k++) { PointF a = Polar(6.2, k * 45), c = Polar(8.6, k * 45); g.DrawLine(p, a, c); } break;
                    case "arrow-down": g.DrawLines(p, new[] { new PointF(6.5F, 10), new PointF(12, 15.5F), new PointF(17.5F, 10) }); break;
                    case "arrow-up": g.DrawLine(p, 12, 19, 12, 5.5F); g.DrawLines(p, new[] { new PointF(6.5F, 11), new PointF(12, 5.5F), new PointF(17.5F, 11) }); break;
                    case "qr":
                        foreach (PointF c in new[] { new PointF(4, 4), new PointF(14, 4), new PointF(4, 14) })
                            using (GraphicsPath sq = RoundedF(new RectangleF(c.X, c.Y, 6, 6), 1.2F)) g.DrawPath(p, sq);
                        g.FillRectangle(b, 6, 6, 2, 2); g.FillRectangle(b, 16, 6, 2, 2); g.FillRectangle(b, 6, 16, 2, 2);
                        g.FillRectangle(b, 14, 14, 2.4F, 2.4F); g.FillRectangle(b, 18, 14, 2.4F, 2.4F); g.FillRectangle(b, 14, 18, 2.4F, 2.4F); g.FillRectangle(b, 18, 18, 2.4F, 2.4F);
                        break;
                    // 以下仅用于聊天壁纸涂鸦。
                    case "heart": using (GraphicsPath heart = new GraphicsPath()) { heart.AddBezier(12, 20, 5, 15.5F, 3, 12, 3, 8.8F); heart.AddBezier(3, 8.8F, 3, 6, 5.2F, 4, 7.8F, 4); heart.AddBezier(7.8F, 4, 9.6F, 4, 11.2F, 5.1F, 12, 6.8F); heart.AddBezier(12, 6.8F, 12.8F, 5.1F, 14.4F, 4, 16.2F, 4); heart.AddBezier(16.2F, 4, 18.8F, 4, 21, 6, 21, 8.8F); heart.AddBezier(21, 8.8F, 21, 12, 19, 15.5F, 12, 20); g.DrawPath(p, heart); } break;
                    case "star": { PointF[] star = new PointF[10]; for (int k = 0; k < 10; k++) star[k] = Polar(k % 2 == 0 ? 9.5 : 4.2, k * 36 - 90); using (GraphicsPath shape = new GraphicsPath()) { shape.AddPolygon(star); g.DrawPath(p, shape); } } break;
                    case "sparkle": using (GraphicsPath spark = new GraphicsPath()) { spark.AddBezier(12, 3, 12.8F, 9, 15, 11.2F, 21, 12); spark.AddBezier(21, 12, 15, 12.8F, 12.8F, 15, 12, 21); spark.AddBezier(12, 21, 11.2F, 15, 9, 12.8F, 3, 12); spark.AddBezier(3, 12, 9, 11.2F, 11.2F, 9, 12, 3); g.DrawPath(p, spark); } break;
                    case "cloud": using (GraphicsPath cloud = new GraphicsPath()) { cloud.AddArc(3, 10.5F, 7, 7, 90, 180); cloud.AddArc(6.5F, 5, 9, 9, 190, 150); cloud.AddArc(13, 8.5F, 8, 8, 260, 190); cloud.CloseFigure(); g.DrawPath(p, cloud); } break;
                    case "music": g.DrawEllipse(p, 4.5F, 15, 5, 4.2F); g.DrawEllipse(p, 14.5F, 13, 5, 4.2F); g.DrawLines(p, new[] { new PointF(9.5F, 17), new PointF(9.5F, 5.5F), new PointF(19.5F, 3.5F), new PointF(19.5F, 15) }); g.DrawLine(p, 9.5F, 9, 19.5F, 7); break;
                    case "coffee": g.DrawLines(p, new[] { new PointF(4.5F, 9), new PointF(5.5F, 17.5F), new PointF(7.5F, 19.5F), new PointF(13, 19.5F), new PointF(15, 17.5F), new PointF(16, 9), new PointF(4.5F, 9) }); g.DrawArc(p, 14.5F, 10.5F, 5.5F, 5, -90, 180); g.DrawBezier(p, 8, 3.5F, 7, 5, 9, 5.5F, 8, 7); g.DrawBezier(p, 12, 3.5F, 11, 5, 13, 5.5F, 12, 7); break;
                    case "monitor": using (GraphicsPath screen = RoundedF(new RectangleF(3, 4, 18, 12.5F), 2)) g.DrawPath(p, screen); g.DrawLine(p, 12, 16.5F, 12, 20); g.DrawLine(p, 8, 20, 16, 20); break;
                }
            }
            g.Restore(old);
        }
        private static PointF Polar(double radius, double degrees) { double a = degrees * Math.PI / 180; return new PointF((float)(12 + Math.Cos(a) * radius), (float)(12 + Math.Sin(a) * radius)); }
        public static Label Label(string text, Font font, Color color)
        {
            return new Label { Text = text, Font = font, ForeColor = color, AutoSize = false, TextAlign = ContentAlignment.MiddleLeft, BackColor = Color.Transparent };
        }
        public static string SizeText(long size)
        {
            if (size >= 1073741824) return (size / 1073741824.0).ToString("0.0") + " GB";
            if (size >= 1048576) return (size / 1048576.0).ToString("0.0") + " MB";
            if (size >= 1024) return (size / 1024.0).ToString("0.0") + " KB";
            return size + " B";
        }
        internal static string FileExtensionLabel(string fileName)
        {
            string ext = System.IO.Path.GetExtension(fileName ?? "").TrimStart('.').ToUpperInvariant();
            if (ext.Length == 0 || ext.Length > 4) return "";
            for (int i = 0; i < ext.Length; i++) if (!Char.IsLetterOrDigit(ext[i])) return "";
            return ext;
        }
        internal static string FileKind(string fileName)
        {
            string ext = System.IO.Path.GetExtension(fileName ?? "").TrimStart('.').ToUpperInvariant();
            switch (ext)
            {
                case "PNG": case "JPG": case "JPEG": case "GIF": case "WEBP": case "BMP": case "SVG": case "ICO": case "HEIC": case "AVIF": return "image";
                case "MP4": case "MKV": case "WEBM": case "MOV": case "AVI": case "FLV": case "WMV": case "M4V": return "video";
                case "MP3": case "WAV": case "FLAC": case "AAC": case "OGG": case "M4A": case "OPUS": return "audio";
                case "ZIP": case "RAR": case "7Z": case "TAR": case "GZ": case "BZ2": case "XZ": return "archive";
                case "PDF": case "DOC": case "DOCX": case "XLS": case "XLSX": case "PPT": case "PPTX": case "TXT": case "MD": case "CSV": case "JSON": case "XML": return "doc";
                case "APK": case "EXE": case "MSI": case "DMG": case "DEB": case "RPM": return "app";
                default: return "other";
            }
        }
        // 六类格式各取一个饱和色相（粉/紫/青/琥珀/蓝/绿），未归类为石板灰；白字对比度约 4:1 以上。
        // 夜间略压暗避免刺眼。Android FileBadge.kindColors 使用同一组色值。
        internal static void FileKindColors(string kind, out Color fill, out Color ink)
        {
            bool dark = Dark;
            switch (kind)
            {
                case "image": fill = dark ? Color.FromArgb(190, 38, 106) : Color.FromArgb(219, 39, 119); break;
                case "video": fill = dark ? Color.FromArgb(110, 56, 206) : Color.FromArgb(124, 58, 237); break;
                case "audio": fill = dark ? Color.FromArgb(17, 122, 115) : Color.FromArgb(15, 139, 130); break;
                case "archive": fill = dark ? Color.FromArgb(164, 78, 14) : Color.FromArgb(180, 83, 9); break;
                case "doc": fill = dark ? Color.FromArgb(36, 88, 205) : Color.FromArgb(37, 99, 235); break;
                case "app": fill = dark ? Color.FromArgb(22, 114, 58) : Color.FromArgb(21, 128, 61); break;
                default: fill = dark ? Color.FromArgb(84, 98, 119) : Color.FromArgb(100, 116, 139); break;
            }
            ink = Color.White;
        }
        // 取自 Section 字体：系统缺少雅黑时随 Font 的替代字体回退，不会在静态初始化时抛异常。
        private static readonly FontFamily BadgeFamily = Section.FontFamily;
        // 传输列表与访客页的格式徽章：传输中在文件页上叠加进度环，格式缩写保留在环内。
        internal static void DrawFileBadge(Graphics g, Rectangle bounds, string fileName, bool dimmed = false, bool active = false, int percent = 0)
        {
            DrawFilePage(g, bounds, fileName, dimmed, active ? percent : -1, null);
        }
        // 统一文件格式图标：右上折角的文件页，按格式着色并写白色格式缩写；无扩展名时画三条正文线。
        // progress>=0 时叠加进度环；glyph 不为空时以发送/取消/下载符号代替格式缩写。
        // 几何按 44 单位网格从 bounds 换算，与 Android FileBadge 一致；已结束的文件用浅灰页面和弱化文字。
        internal static void DrawFilePage(Graphics g, Rectangle bounds, string fileName, bool dimmed, int progress, string glyph)
        {
            float size = Math.Min(bounds.Width, bounds.Height);
            if (size <= 0) return;
            float u = size / 44F, cx = bounds.X + bounds.Width / 2F, top = bounds.Y + (bounds.Height - size) / 2F, cy = top + 25.5F * u;
            RectangleF page = new RectangleF(cx - 17F * u, top + u, 34F * u, 42F * u);
            Color fill, ink;
            if (dimmed) { fill = Ice; ink = Muted; }
            else FileKindColors(FileKind(fileName), out fill, out ink);
            SmoothingMode smoothing = g.SmoothingMode; g.SmoothingMode = SmoothingMode.AntiAlias;
            try
            {
                float radius = 5F * u, fold = 11F * u, inner = 2.5F * u;
                using (GraphicsPath body = new GraphicsPath())
                {
                    body.AddLine(page.Left + radius, page.Top, page.Right - fold, page.Top);
                    body.AddLine(page.Right - fold, page.Top, page.Right, page.Top + fold);
                    body.AddArc(page.Right - 2 * radius, page.Bottom - 2 * radius, 2 * radius, 2 * radius, 0, 90);
                    body.AddArc(page.Left, page.Bottom - 2 * radius, 2 * radius, 2 * radius, 90, 90);
                    body.AddArc(page.Left, page.Top, 2 * radius, 2 * radius, 180, 90);
                    body.CloseFigure();
                    using (SolidBrush brush = new SolidBrush(fill)) g.FillPath(brush, body);
                    if (dimmed) using (Pen edge = new Pen(Color.FromArgb(56, ink), Math.Max(1F, u))) g.DrawPath(edge, body);
                }
                using (GraphicsPath flap = new GraphicsPath())
                {
                    flap.AddLine(page.Right - fold, page.Top, page.Right - fold, page.Top + fold - inner);
                    flap.AddArc(page.Right - fold, page.Top + fold - 2 * inner, 2 * inner, 2 * inner, 180, -90);
                    flap.AddLine(page.Right - fold + inner, page.Top + fold, page.Right, page.Top + fold);
                    flap.CloseFigure();
                    using (SolidBrush brush = new SolidBrush(Blend(ink, fill, dimmed ? .22F : .30F))) g.FillPath(brush, flap);
                }
                if (progress >= 0)
                {
                    float r = 13F * u; RectangleF ring = new RectangleF(cx - r, cy - r, 2 * r, 2 * r);
                    using (Pen track = new Pen(Color.FromArgb(80, ink), 2.2F * u)) g.DrawEllipse(track, ring);
                    using (Pen done = new Pen(ink, 2.2F * u) { StartCap = LineCap.Round, EndCap = LineCap.Round }) g.DrawArc(done, ring, -90, 360F * Math.Max(3, Math.Min(100, progress)) / 100F);
                }
                if (!String.IsNullOrEmpty(glyph))
                {
                    float box = (progress >= 0 ? 16F : 20F) * u;
                    Glyph(g, glyph, new RectangleF(cx - box / 2F, cy - box / 2F, box, box), ink);
                    return;
                }
                string ext = FileExtensionLabel(fileName);
                if (ext.Length > 0)
                {
                    // 格式缩写按字形轮廓填充：小字号下仍保持粗体字重，也不会像 ClearType 那样在饱和底色上镶彩边。
                    // 基线按大写字母高度约 0.7em 对齐到内容中心。
                    float em = (ext.Length > 3 ? 9.6F : 11F) * u * (progress >= 0 ? (ext.Length > 3 ? .78F : .88F) : 1F);
                    float ascent = em * BadgeFamily.GetCellAscent(FontStyle.Bold) / BadgeFamily.GetEmHeight(FontStyle.Bold);
                    using (StringFormat format = (StringFormat)StringFormat.GenericTypographic.Clone())
                    using (GraphicsPath label = new GraphicsPath())
                    using (SolidBrush brush = new SolidBrush(ink))
                    {
                        format.Alignment = StringAlignment.Center; format.FormatFlags |= StringFormatFlags.NoWrap;
                        label.AddString(ext, BadgeFamily, (int)FontStyle.Bold, em, new RectangleF(page.Left - 4F * u, cy + .35F * em - ascent, page.Width + 8F * u, em * 2F), format);
                        g.FillPath(brush, label);
                    }
                }
                else if (progress < 0)
                {
                    using (Pen lines = new Pen(Color.FromArgb(dimmed ? 150 : 225, ink), 2.2F * u) { StartCap = LineCap.Round, EndCap = LineCap.Round })
                    {
                        float x = cx - 9F * u;
                        g.DrawLine(lines, x, top + 20F * u, x + 18F * u, top + 20F * u);
                        g.DrawLine(lines, x, top + 26F * u, x + 18F * u, top + 26F * u);
                        g.DrawLine(lines, x, top + 32F * u, x + 11F * u, top + 32F * u);
                    }
                }
            }
            finally { g.SmoothingMode = smoothing; }
        }
        // 设置页色板圆点：单色为强调色；baseColor 不为空时左上半为壁纸底色、右下半为强调色（主题预设）。
        // 细描边保证浅色壁纸在浅色按钮上可辨；marked 时在圆内画白色对勾表示当前选中。
        internal static void DrawSwatch(Graphics g, RectangleF dot, Color accent, Color baseColor, bool marked, float scale)
        {
            SmoothingMode smoothing = g.SmoothingMode; g.SmoothingMode = SmoothingMode.AntiAlias;
            try
            {
                using (GraphicsPath circle = new GraphicsPath())
                {
                    circle.AddEllipse(dot);
                    using (SolidBrush brush = new SolidBrush(baseColor.IsEmpty ? accent : baseColor)) g.FillPath(brush, circle);
                    if (!baseColor.IsEmpty)
                    {
                        GraphicsState clip = g.Save(); g.SetClip(circle, CombineMode.Intersect);
                        using (SolidBrush brush = new SolidBrush(accent)) g.FillPolygon(brush, new[] { new PointF(dot.Right + 1, dot.Top - 1), new PointF(dot.Right + 1, dot.Bottom + 1), new PointF(dot.Left - 1, dot.Bottom + 1) });
                        g.Restore(clip);
                    }
                }
                using (Pen edge = new Pen(Dark ? Color.FromArgb(56, 255, 255, 255) : Color.FromArgb(36, 0, 0, 0), Math.Max(1F, scale))) g.DrawEllipse(edge, RectangleF.Inflate(dot, -.5F * scale, -.5F * scale));
                if (marked)
                    using (Pen check = new Pen(Color.White, 1.8F * scale) { StartCap = LineCap.Round, EndCap = LineCap.Round, LineJoin = LineJoin.Round })
                        g.DrawLines(check, new[] { new PointF(dot.Left + dot.Width * .28F, dot.Top + dot.Height * .52F), new PointF(dot.Left + dot.Width * .44F, dot.Top + dot.Height * .68F), new PointF(dot.Left + dot.Width * .72F, dot.Top + dot.Height * .36F) });
            }
            finally { g.SmoothingMode = smoothing; }
        }
        public static Bitmap Avatar(int size) { return Avatar(size, "Q"); }
        public static Bitmap Avatar(int size, string name)
        {
            Bitmap image = new Bitmap(size, size);
            using (Graphics g = Graphics.FromImage(image))
            {
                g.SmoothingMode = SmoothingMode.AntiAlias;
                using (SolidBrush b = new SolidBrush(AvatarColor(name))) g.FillEllipse(b, 1, 1, size - 2, size - 2);
                string initial = String.IsNullOrEmpty(name) ? "?" : System.Globalization.StringInfo.GetNextTextElement(name);
                using (Font font = UiFont(size * .38F, FontStyle.Bold, GraphicsUnit.Pixel))
                using (SolidBrush brush = new SolidBrush(Color.White))
                using (StringFormat format = new StringFormat { Alignment = StringAlignment.Center, LineAlignment = StringAlignment.Center })
                    g.DrawString(initial, font, brush, new RectangleF(0, 0, size, size), format);
            }
            return image;
        }
        public static int AvatarHalo(int size) { return (int)Math.Ceiling(size * .1F); }
        public static Bitmap ContactAvatar(int size, string identity, bool online, string avatar = null)
        {
            int halo=AvatarHalo(size), extent=size+halo*2;
            Bitmap image=new Bitmap(extent,extent);
            using(Graphics g=Graphics.FromImage(image))
            {
                g.SmoothingMode=SmoothingMode.AntiAlias;
                EmojiAvatars.Draw(g,new Rectangle(halo,halo,size,size),identity,avatar);
                // 在线：右下角绿点，外圈取界面底色与头像分隔；离线不加任何标记，头像主体像素保持一致。
                if(online)
                {
                    float dot=Math.Max(9F,size*.3F),ring=Math.Max(1.5F,size*.055F);
                    RectangleF outer=new RectangleF(halo+size-dot*.86F,halo+size-dot*.86F,dot,dot);
                    using(SolidBrush b=new SolidBrush(Surface))g.FillEllipse(b,outer);
                    using(SolidBrush b=new SolidBrush(Online))g.FillEllipse(b,RectangleF.Inflate(outer,-ring,-ring));
                }
            }
            return image;
        }
        // 列表与选择器反复绘制同一头像：按尺寸、身份和在线状态复用位图，调用方不得释放返回值。
        private static readonly Dictionary<string, Bitmap> avatars = new Dictionary<string, Bitmap>();
        internal static Bitmap CachedAvatar(int size, string identity, bool online, string avatar = null)
        {
            string key = size + "|" + (online ? "1" : "0") + "|" + identity + "|" + avatar; Bitmap image;
            if (avatars.TryGetValue(key, out image)) return image;
            if (avatars.Count >= 192) { foreach (Bitmap stale in avatars.Values) stale.Dispose(); avatars.Clear(); }
            image = ContactAvatar(size, identity, online, avatar); avatars[key] = image; return image;
        }
        public static Color AvatarColor(string name)
        {
            Color[] colors = { Color.FromArgb(102, 169, 224), Color.FromArgb(126, 155, 219), Color.FromArgb(101, 188, 165), Color.FromArgb(220, 161, 105), Color.FromArgb(163, 140, 201) };
            uint hash = 0; foreach (char c in name ?? "") hash = unchecked(hash * 31 + c);
            return colors[hash % colors.Length];
        }
        public static GraphicsPath Rounded(Rectangle bounds, int radius) { return RoundedF(bounds, radius); }
        public static GraphicsPath RoundedF(RectangleF bounds, float radius)
        {
            GraphicsPath path = new GraphicsPath(); radius = Math.Min(radius, Math.Min(bounds.Width, bounds.Height) / 2);
            if (radius <= .5F) { path.AddRectangle(bounds); return path; }
            float d = radius * 2;
            path.AddArc(bounds.Left, bounds.Top, d, d, 180, 90); path.AddArc(bounds.Right - d, bounds.Top, d, d, 270, 90);
            path.AddArc(bounds.Right - d, bounds.Bottom - d, d, d, 0, 90); path.AddArc(bounds.Left, bounds.Bottom - d, d, d, 90, 90); path.CloseFigure(); return path;
        }
        // 程序图标与 Android res/drawable/ic_feiq.xml 同一几何（48 单位网格）：经典蓝圆底 + 白色对话气泡，气泡中部镂空一道横线。
        // 颜色固定，不随主题强调色变化；气泡顶点取整到像素，16/20/24 像素的托盘与任务栏小图标边缘仍然清晰。
        public static Bitmap AppLogo(int size)
        {
            Bitmap image = new Bitmap(size, size);
            using (Graphics g = Graphics.FromImage(image)) DrawLogo(g, new RectangleF(0, 0, size, size));
            return image;
        }
        public static void DrawLogo(Graphics g, RectangleF bounds)
        {
            GraphicsState state = g.Save();
            g.SmoothingMode = SmoothingMode.AntiAlias; g.PixelOffsetMode = PixelOffsetMode.HighQuality;
            float size = Math.Min(bounds.Width, bounds.Height); g.TranslateTransform(bounds.X, bounds.Y);
            Func<float, float> at = v => (float)Math.Floor(v * size / 48F + .5F);
            using (SolidBrush blue = new SolidBrush(Color.FromArgb(51, 144, 236))) g.FillEllipse(blue, 2 * size / 48F, 2 * size / 48F, 44 * size / 48F, 44 * size / 48F);
            using (SolidBrush white = new SolidBrush(Color.White))
            using (GraphicsPath bubble = new GraphicsPath(FillMode.Alternate))
            {
                bubble.AddPolygon(new[] { new PointF(at(12), at(13)), new PointF(at(36), at(13)), new PointF(at(36), at(30)), new PointF(at(23), at(30)), new PointF(at(16), at(36)), new PointF(at(16), at(30)), new PointF(at(12), at(30)) });
                bubble.AddRectangle(RectangleF.FromLTRB(at(18), at(19), at(30), Math.Max(at(19) + 1, at(22))));
                g.FillPath(white, bubble);
            }
            g.Restore(state);
        }
        private static Icon MakeIcon()
        {
            using (System.IO.MemoryStream stream = new System.IO.MemoryStream(AppIconBytes()))
            using (Icon icon = new Icon(stream, new Size(32,32))) return (Icon)icon.Clone();
        }
        public static byte[] AppIconBytes()
        {
            // 不序列化 GetHicon 的设备相关位图：该路径可能丢失颜色/透明度。
            // EXE 与运行时图标共用显式 32-bit BGRA、多尺寸 ICO，完全不依赖主题和显示设备。
            // 20/40 对应 125% 缩放下的小/大图标，托盘与窗口不必再从相邻尺寸缩放。
            int[] sizes={16,20,24,32,40,48,64,128,256};
            using(System.IO.MemoryStream stream=new System.IO.MemoryStream())
            using(System.IO.BinaryWriter writer=new System.IO.BinaryWriter(stream))
            {
                writer.Write((ushort)0);writer.Write((ushort)1);writer.Write((ushort)sizes.Length);
                int offset=6+16*sizes.Length;
                foreach(int size in sizes) {
                    int length=40+size*size*4+((size+31)/32)*4*size;
                    writer.Write((byte)(size==256?0:size));writer.Write((byte)(size==256?0:size));writer.Write((ushort)0);
                    writer.Write((ushort)1);writer.Write((ushort)32);writer.Write(length);writer.Write(offset);offset+=length;
                }
                foreach(int size in sizes) using(Bitmap bitmap=AppLogo(size)) {
                    int stride=((size+31)/32)*4;
                    writer.Write(40);writer.Write(size);writer.Write(size*2);writer.Write((ushort)1);writer.Write((ushort)32);
                    writer.Write(0);writer.Write(size*size*4);writer.Write(0);writer.Write(0);writer.Write(0);writer.Write(0);
                    for(int y=size-1;y>=0;y--)for(int x=0;x<size;x++) {Color c=bitmap.GetPixel(x,y);writer.Write(c.B);writer.Write(c.G);writer.Write(c.R);writer.Write(c.A);}
                    for(int y=size-1;y>=0;y--) {byte[] mask=new byte[stride];for(int x=0;x<size;x++)if(bitmap.GetPixel(x,y).A==0)mask[x/8]|=(byte)(128>>(x%8));writer.Write(mask);}
                }
                return stream.ToArray();
            }
        }
        // Windows 10 1809+ 的原生滚动条跟随深浅主题；旧系统忽略主题名，仍保持可用。
        public static void ThemeScrollbars(Control control)
        {
            control.HandleCreated += delegate { ApplyScrollTheme(control); };
            if (control.IsHandleCreated) ApplyScrollTheme(control);
        }
        private static void ApplyScrollTheme(Control control)
        {
            try { SetWindowTheme(control.Handle, Dark ? "DarkMode_Explorer" : "Explorer", null); }
            catch (DllNotFoundException) { } catch (EntryPointNotFoundException) { }
        }
        internal static bool Windows11 { get { return Environment.OSVersion.Version.Major >= 10 && Environment.OSVersion.Version.Build >= 22000; } }
        internal static void RoundWindow(IntPtr handle, int preference)
        {
            try { DwmSetWindowAttribute(handle, 33, ref preference, sizeof(int)); }
            catch (DllNotFoundException) { } catch (EntryPointNotFoundException) { }
        }
        [StructLayout(LayoutKind.Sequential)] private struct WindowMargins { internal int Left, Right, Top, Bottom; }
        internal static void WindowShadow(IntPtr handle)
        {
            // 仅请求此窗口的系统合成阴影，不创建抢焦点的影子窗口、不改变系统视觉设置。
            try
            {
                int policy = 2;
                DwmSetWindowAttribute(handle, 2, ref policy, sizeof(int));
                WindowMargins margins = new WindowMargins { Left = 1, Right = 1, Top = 1, Bottom = 1 };
                DwmExtendFrameIntoClientArea(handle, ref margins);
                RoundWindow(handle, 1);
            }
            catch (DllNotFoundException) { } catch (EntryPointNotFoundException) { }
        }
        [DllImport("dwmapi.dll")] private static extern int DwmSetWindowAttribute(IntPtr window, int attribute, ref int value, int size);
        [DllImport("dwmapi.dll")] private static extern int DwmExtendFrameIntoClientArea(IntPtr window, ref WindowMargins margins);
        [DllImport("uxtheme.dll", CharSet = CharSet.Unicode)] private static extern int SetWindowTheme(IntPtr window, string application, string list);
    }
}
