using System;
using System.Collections.Generic;
using System.Drawing;
using System.Windows.Forms;

namespace FeiqLight
{
    public sealed partial class SettingsDialog
    {
        internal Func<UpdateChecker> FetchUpdate;
        private ToggleSwitch autoCheckUpdates;

        private void BuildAboutPage(bool automatic)
        {
            var page = (SettingsCardPage)pages[(int)SettingsPage.About];
            var brand = new Panel { Height = 80, BackColor = Theme.Surface };
            var logo = new PictureBox
            {
                Dock = DockStyle.Left, Width = 64, Image = Theme.AppLogo(128),
                SizeMode = PictureBoxSizeMode.Zoom, AccessibleName = "飞Q图标"
            };
            logo.Disposed += delegate { logo.Image.Dispose(); };
            var identity = new Panel { Dock = DockStyle.Fill, Padding = new Padding(14, 8, 0, 0) };
            Label version = Theme.Label(
                "Windows  " + typeof(SettingsDialog).Assembly.GetName().Version.ToString(3), Theme.Body, Theme.Muted);
            version.AccessibleName = "关于版本";
            version.Dock = DockStyle.Top;
            version.Height = 28;
            Label title = Theme.Label("飞Q", Theme.Section, Theme.Ink);
            title.Dock = DockStyle.Top;
            title.Height = 32;
            identity.Controls.Add(version);
            identity.Controls.Add(title);
            brand.Controls.Add(identity);
            brand.Controls.Add(logo);
            Label intro = Theme.Label("局域网聊天、文件传输与远程控制", Theme.Body, Theme.Muted);
            intro.Height = 44;
            Button repository = Theme.Button("GitHub 项目", delegate
            {
                MessageLinks.Open(this, AboutDialog.RepositoryUrl);
            }, false);
            Button update = Theme.Button("检查更新", null, false);
            update.AccessibleName = "关于：检查更新";
            update.Click += async delegate { await UpdatePrompt.Check(this, update, FetchUpdate); };
            autoCheckUpdates = new ToggleSwitch
            {
                Text = "自动检查更新", Checked = automatic, Height = 40,
                AccessibleName = "自动检查更新", BackColor = Theme.Surface
            };
            Label license = Theme.Label("内置表情与头像：Twemoji · CC BY 4.0\n© Twitter, Inc. 及贡献者", Theme.Small, Theme.Muted);
            license.Height = 64;
            var fields = new List<Control> { brand, intro, repository, autoCheckUpdates, update, license };
            foreach (Control field in fields)
            {
                field.Margin = new Padding(18, 8, 18, 4);
                Button button = field as Button;
                if (button != null)
                {
                    button.Height = 40;
                    StyleAction(button);
                }
                page.Controls.Add(field);
            }
            page.Cards.Add(fields);
        }
    }
}
