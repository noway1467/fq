using System;
using System.Collections.Generic;
using System.Drawing;
using System.Runtime.InteropServices;
using System.Windows.Forms;

namespace FeiqLight
{
    internal sealed partial class GuestWindow
    {
        private readonly RoundedPanel qrCard = new RoundedPanel
        {
            Radius = 12,
            Border = Color.Empty,
            Visible = false
        };
        private readonly PictureBox qrImage = new PictureBox
        {
            SizeMode = PictureBoxSizeMode.CenterImage,
            BackColor = Color.White,
            Cursor = Cursors.Hand
        };
        private readonly Label qrHint = Theme.Label(I18n.T("手机扫码直接访问"), Theme.Small, Theme.Muted);
        private readonly RoundedPanel permissionPill = new RoundedPanel
        {
            Radius = 10,
            Border = Color.Empty,
            Visible = false
        };
        private readonly Label permissionLabel = Theme.Label("", Theme.Small, Theme.Muted);
        private string cachedQrUrl;
        private int cachedQrSize;
        private Bitmap cachedQrBitmap;
        private GuestQrDialog qrDialog;

        private void InitializeQrSection()
        {
            qrCard.AccessibleName = I18n.T("临时传输二维码");
            qrImage.AccessibleName = I18n.T("扫码访问二维码");
            qrImage.Click += delegate { OpenQr(); };
            tips.SetToolTip(qrImage, I18n.T("点击查看大图二维码"));
            qrHint.TextAlign = ContentAlignment.MiddleCenter;
            qrHint.AutoEllipsis = true;
            qrCard.Controls.Add(qrImage);
            qrCard.Controls.Add(qrHint);

            permissionPill.AccessibleName = I18n.T("当前分享权限");
            permissionLabel.TextAlign = ContentAlignment.MiddleCenter;
            permissionLabel.AutoEllipsis = true;
            permissionPill.Controls.Add(permissionLabel);

            inspectorPane.Controls.Add(qrCard);
            inspectorPane.Controls.Add(permissionPill);
        }

        private void ConfigureLifetimeAutoSave()
        {
            lifetime.Leave += delegate { TryAutoSaveLifetime(false); };
            lifetime.KeyDown += delegate(object sender, KeyEventArgs e)
            {
                if (e.KeyCode == Keys.Enter)
                {
                    e.SuppressKeyPress = true;
                    TryAutoSaveLifetime(true);
                }
            };
        }

        private void TryAutoSaveLifetime(bool forceFeedback)
        {
            if (loadingConfig || session != null || IsDisposed || Disposing) return;
            try
            {
                int minutes = GuestTransfer.ParseLifetime(lifetime.Text, lifetimeUnit);
                bool unchanged = minutes == network.Settings.GuestLifetimeMinutes &&
                    lifetimeUnit == network.Settings.GuestLifetimeUnit;
                if (unchanged && !forceFeedback)
                {
                    if (stateError) SetState("", false);
                    return;
                }
                SaveLifetime();
                SetState("有效期已保存", false);
            }
            catch (Exception error)
            {
                SetState(error.Message, true);
                if (forceFeedback && !lifetime.ReadOnly) lifetime.Focus();
            }
        }

        private string BuildPermissionSummary()
        {
            GuestTransfer current = session;
            if (current == null || !current.Active) return "";
            var parts = new List<string>(3);
            if (current.AllowUpload) parts.Add(I18n.T("允许上传"));
            else if (files.Items.Count > 0) parts.Add(I18n.T("仅下载"));
            if (current.AllowText) parts.Add(I18n.T("文本互传"));
            string ip = addressPicker.SelectedItem;
            if (!String.IsNullOrEmpty(ip)) parts.Add(ip);
            return String.Join(" · ", parts);
        }

        private int LayoutActiveQrAndPill(int width, int availableHeight, float scale, bool split, int topY)
        {
            int gap = (int)Math.Round(10 * scale);
            int pad = (int)Math.Round(10 * scale);
            int pillHeight = (int)Math.Round(28 * scale);
            int hintHeight = (int)Math.Round(18 * scale);
            int hintGap = (int)Math.Round(4 * scale);
            int minQrBox = (int)Math.Round(84 * scale);
            int minQrCardHeight = minQrBox + pad * 2 + hintHeight + hintGap;
            int remaining = availableHeight - topY;
            bool showInlineQr = split && remaining >= minQrCardHeight + gap + pillHeight;

            string summaryText = BuildPermissionSummary();
            if (permissionLabel.Text != summaryText)
            {
                permissionLabel.Text = summaryText;
                tips.SetToolTip(permissionLabel, summaryText);
            }

            if (showInlineQr)
            {
                int cardHeight = Math.Min((int)Math.Round(248 * scale), remaining - gap - pillHeight);
                qrCard.Visible = true;
                qrCard.SetBounds(0, topY, width, cardHeight);
                int maxQrBox = Math.Min(width - pad * 2, cardHeight - pad * 2 - hintHeight - hintGap);
                int qrBoxSize = Math.Min((int)Math.Round(196 * scale), Math.Max(1, maxQrBox));
                int blockHeight = qrBoxSize + hintGap + hintHeight;
                int qrX = (width - qrBoxSize) / 2;
                int qrY = Math.Max(pad / 2, (cardHeight - blockHeight) / 2);
                qrImage.SetBounds(qrX, qrY, qrBoxSize, qrBoxSize);
                qrHint.SetBounds(pad, qrImage.Bottom + hintGap, Math.Max(10, width - pad * 2), hintHeight);

                permissionPill.Visible = summaryText.Length > 0;
                if (permissionPill.Visible)
                {
                    permissionPill.SetBounds(0, qrCard.Bottom + gap, width, pillHeight);
                    permissionLabel.SetBounds(pad, 0, Math.Max(10, width - pad * 2), pillHeight);
                    return permissionPill.Bottom;
                }
                return qrCard.Bottom;
            }

            qrCard.Visible = false;
            ClearInlineQrBitmap();
            permissionPill.Visible = summaryText.Length > 0;
            if (permissionPill.Visible)
            {
                permissionPill.SetBounds(0, topY, width, pillHeight);
                permissionLabel.SetBounds(pad, 0, Math.Max(10, width - pad * 2), pillHeight);
                return permissionPill.Bottom;
            }
            return topY;
        }

        private void HideActiveQrAndPill()
        {
            qrCard.Visible = false;
            permissionPill.Visible = false;
            ClearInlineQrBitmap();
        }

        private void RefreshInlineQr()
        {
            GuestTransfer current = session;
            bool active = current != null && current.Active && addressPicker.SelectedItem != null;
            if (!active)
            {
                ClearInlineQrBitmap();
                CloseQrDialog();
                return;
            }
            string summaryText = BuildPermissionSummary();
            if (permissionLabel.Text != summaryText)
            {
                permissionLabel.Text = summaryText;
                tips.SetToolTip(permissionLabel, summaryText);
            }
            string url = current.Url(addressPicker.SelectedItem);
            if (qrDialog != null && !qrDialog.IsDisposed)
            {
                qrDialog.UpdateContent(url, summaryText);
            }
            if (!qrCard.Visible || qrImage.Width < 64 || qrImage.Height < 64) return;
            int targetPixels = Math.Max(64, Math.Min(qrImage.Width, qrImage.Height) - 8);
            if (cachedQrUrl == url && cachedQrSize == targetPixels && cachedQrBitmap != null) return;
            try
            {
                Bitmap next = QrEncoder.CreateBitmap(url, targetPixels);
                Bitmap previous = cachedQrBitmap;
                cachedQrBitmap = next;
                cachedQrUrl = url;
                cachedQrSize = targetPixels;
                qrImage.Image = next;
                if (previous != null) previous.Dispose();
            }
            catch (Exception)
            {
                ClearInlineQrBitmap();
            }
        }

        private void ClearInlineQrBitmap()
        {
            qrImage.Image = null;
            if (cachedQrBitmap != null)
            {
                cachedQrBitmap.Dispose();
                cachedQrBitmap = null;
            }
            cachedQrUrl = null;
            cachedQrSize = 0;
        }

        private void ApplyQrColors()
        {
            qrCard.BackColor = Theme.Canvas;
            qrCard.Fill = Theme.Surface;
            qrHint.BackColor = Theme.Surface;
            qrHint.ForeColor = Theme.Muted;
            permissionPill.BackColor = Theme.Canvas;
            permissionPill.Fill = Theme.Ice;
            permissionLabel.BackColor = Theme.Ice;
            permissionLabel.ForeColor = Theme.Muted;
            qrCard.Invalidate();
            permissionPill.Invalidate();
        }

        private void ApplyQrLanguage()
        {
            qrCard.AccessibleName = I18n.T("临时传输二维码");
            qrImage.AccessibleName = I18n.T("扫码访问二维码");
            qrHint.Text = I18n.T("手机扫码直接访问");
            tips.SetToolTip(qrImage, I18n.T("点击查看大图二维码"));
            permissionPill.AccessibleName = I18n.T("当前分享权限");
            string summaryText = BuildPermissionSummary();
            if (permissionLabel.Text != summaryText)
            {
                permissionLabel.Text = summaryText;
                tips.SetToolTip(permissionLabel, summaryText);
            }
            if (qrDialog != null && !qrDialog.IsDisposed)
            {
                qrDialog.ApplyLanguage();
                if (session != null && session.Active) qrDialog.UpdateSummary(summaryText);
            }
        }

        private void CloseQrDialog()
        {
            GuestQrDialog dialog = qrDialog;
            qrDialog = null;
            if (dialog != null)
            {
                if (!dialog.IsDisposed) dialog.Close();
                if (!dialog.IsDisposed) dialog.Dispose();
            }
        }

        private void OpenQr()
        {
            try
            {
                string url = Link();
                string summaryText = BuildPermissionSummary();
                if (qrDialog != null && !qrDialog.IsDisposed)
                {
                    qrDialog.UpdateContent(url, summaryText);
                    ShowOrActivate(qrDialog, this);
                    return;
                }
                GuestQrDialog dialog = new GuestQrDialog(url, summaryText, monoFont);
                dialog.FormClosed += delegate
                {
                    if (ReferenceEquals(qrDialog, dialog)) qrDialog = null;
                };
                dialog.Disposed += delegate
                {
                    if (ReferenceEquals(qrDialog, dialog)) qrDialog = null;
                };
                qrDialog = dialog;
                ShowOrActivate(dialog, this);
            }
            catch (Exception error)
            {
                SetState(error.Message, true);
            }
        }

        private sealed class GuestQrDialog : ModernWindow
        {
            private readonly PictureBox qrBox = new PictureBox
            {
                SizeMode = PictureBoxSizeMode.CenterImage,
                BackColor = Color.White
            };
            private readonly RoundedPanel qrShell = new RoundedPanel { Radius = 12, Border = Color.Empty };
            private readonly Label summaryLabel = Theme.Label("", Theme.Small, Theme.Muted);
            private readonly TextBox urlBox = new TextBox { ReadOnly = true, BorderStyle = BorderStyle.None };
            private readonly RoundedPanel urlShell = new RoundedPanel { Radius = 8, Border = Color.Empty };
            private readonly Button copyButton;
            private readonly Button closeButton;
            private readonly Timer copyTimer = new Timer { Interval = 1800 };
            private string copyLabel = "复制链接";
            private Bitmap qrBitmap;
            private string currentUrl;
            private string renderedQrUrl;
            private int renderedQrPixels;

            internal GuestQrDialog(string url, string summaryText, Font monoFont)
            {
                Text = I18n.T("临时传输二维码");
                ClientSize = new Size(360, 468);
                MinimumSize = new Size(320, 420);
                FormBorderStyle = FormBorderStyle.None;
                StartPosition = FormStartPosition.CenterParent;
                UseSecondaryChrome();

                qrBox.AccessibleName = I18n.T("扫码访问二维码");
                qrShell.Controls.Add(qrBox);

                summaryLabel.TextAlign = ContentAlignment.MiddleCenter;
                summaryLabel.AutoEllipsis = true;

                urlBox.Font = monoFont;
                urlBox.AccessibleName = I18n.T("临时传输链接");
                Theme.AttachEditMenu(urlBox);
                urlShell.Controls.Add(urlBox);

                copyButton = Theme.Button(I18n.T("复制链接"), delegate { CopyUrl(); }, true);
                closeButton = Theme.Button(I18n.T("关闭"), delegate { Close(); }, false);
                copyTimer.Tick += delegate
                {
                    if (!IsDisposed) ResetCopyFeedback();
                };

                Surface.Controls.AddRange(new Control[]
                {
                    qrShell, summaryLabel, urlShell, copyButton, closeButton
                });
                Surface.SizeChanged += delegate { LayoutContent(); };
                DpiChanged += delegate { LayoutContent(); };
                Theme.Changed += ApplyColors;
                ApplyColors();
                LayoutContent();
                UpdateContent(url, summaryText);
            }

            protected override bool ProcessCmdKey(ref Message msg, Keys keyData)
            {
                if (keyData == Keys.Escape)
                {
                    Close();
                    return true;
                }
                return base.ProcessCmdKey(ref msg, keyData);
            }

            internal void ApplyLanguage()
            {
                if (IsDisposed) return;
                Text = I18n.T("临时传输二维码");
                qrBox.AccessibleName = I18n.T("扫码访问二维码");
                urlBox.AccessibleName = I18n.T("临时传输链接");
                copyButton.Text = I18n.T(copyLabel);
                closeButton.Text = I18n.T("关闭");
            }

            internal void UpdateContent(string url, string summaryText)
            {
                if (IsDisposed) return;
                string nextUrl = url ?? "";
                bool urlChanged = !String.Equals(currentUrl, nextUrl, StringComparison.Ordinal);
                if (urlChanged)
                {
                    ResetCopyFeedback();
                    currentUrl = nextUrl;
                    urlBox.Text = currentUrl;
                }
                UpdateSummary(summaryText);
                if (urlChanged || qrBitmap == null) RebuildQr();
            }

            internal void UpdateSummary(string summaryText)
            {
                if (IsDisposed) return;
                string nextSummary = summaryText ?? "";
                if (!String.Equals(summaryLabel.Text, nextSummary, StringComparison.Ordinal))
                {
                    summaryLabel.Text = nextSummary;
                }
            }

            private void RebuildQr()
            {
                if (IsDisposed || String.IsNullOrEmpty(currentUrl)) return;
                int available = Math.Min(qrBox.ClientSize.Width, qrBox.ClientSize.Height);
                if (available < 64) return;
                int pixels = Math.Min(2048, available);
                if (qrBitmap != null &&
                    String.Equals(renderedQrUrl, currentUrl, StringComparison.Ordinal) &&
                    renderedQrPixels == pixels)
                {
                    return;
                }
                try
                {
                    Bitmap next = QrEncoder.CreateBitmap(currentUrl, pixels);
                    Bitmap previous = qrBitmap;
                    qrBitmap = next;
                    renderedQrUrl = currentUrl;
                    renderedQrPixels = pixels;
                    qrBox.Image = next;
                    if (previous != null) previous.Dispose();
                }
                catch (Exception)
                {
                    ClearQrBitmap();
                }
            }

            private void ClearQrBitmap()
            {
                qrBox.Image = null;
                if (qrBitmap != null)
                {
                    qrBitmap.Dispose();
                    qrBitmap = null;
                }
                renderedQrUrl = null;
                renderedQrPixels = 0;
            }

            private void ResetCopyFeedback()
            {
                copyTimer.Stop();
                copyLabel = "复制链接";
                copyButton.Text = I18n.T(copyLabel);
            }

            private void CopyUrl()
            {
                if (String.IsNullOrEmpty(currentUrl)) return;
                try
                {
                    Clipboard.SetText(currentUrl);
                    copyLabel = "已复制";
                }
                catch (ExternalException)
                {
                    copyLabel = "请重试";
                }
                copyButton.Text = I18n.T(copyLabel);
                copyTimer.Stop();
                copyTimer.Start();
            }

            private void LayoutContent()
            {
                if (IsDisposed || Surface.ClientSize.Width <= 0 || Surface.ClientSize.Height <= 0) return;
                float scale;
                using (Graphics g = CreateGraphics()) scale = Math.Max(1F, g.DpiX / 96F);
                int pad = (int)Math.Round(18 * scale);
                int gap = (int)Math.Round(10 * scale);
                int width = Surface.ClientSize.Width - pad * 2;
                int buttonH = (int)Math.Round(36 * scale);
                int buttonW = (width - gap) / 2;
                int buttonY = Surface.ClientSize.Height - pad - buttonH;
                copyButton.SetBounds(pad, buttonY, buttonW, buttonH);
                closeButton.SetBounds(copyButton.Right + gap, buttonY, width - buttonW - gap, buttonH);

                int urlH = (int)Math.Round(34 * scale);
                int urlY = buttonY - gap - urlH;
                urlShell.SetBounds(pad, urlY, width, urlH);
                int textPad = (int)Math.Round(10 * scale);
                int textH = Math.Max(16, urlBox.PreferredHeight);
                urlBox.SetBounds(textPad, Math.Max(0, (urlH - textH) / 2), Math.Max(10, width - textPad * 2), textH);

                int sumH = (int)Math.Round(22 * scale);
                int sumY = urlY - gap / 2 - sumH;
                summaryLabel.SetBounds(pad, sumY, width, sumH);

                int qrShellH = Math.Max((int)Math.Round(88 * scale), sumY - pad - gap);
                qrShell.SetBounds(pad, pad, width, qrShellH);
                int qrInset = (int)Math.Round(12 * scale);
                qrBox.SetBounds(
                    qrInset, qrInset, Math.Max(64, width - qrInset * 2), Math.Max(64, qrShellH - qrInset * 2));
                RebuildQr();
            }

            private void ApplyColors()
            {
                if (IsDisposed) return;
                Surface.BackColor = Theme.Canvas;
                qrShell.BackColor = Theme.Canvas;
                qrShell.Fill = Color.White;
                summaryLabel.BackColor = Theme.Canvas;
                summaryLabel.ForeColor = Theme.Muted;
                urlShell.BackColor = Theme.Canvas;
                urlShell.Fill = Theme.Ice;
                urlBox.BackColor = Theme.Ice;
                urlBox.ForeColor = Theme.Ink;
                StyleActionButton(copyButton, 4, 8);
                StyleActionButton(closeButton, 0, 8);
                qrShell.Invalidate();
                urlShell.Invalidate();
            }

            protected override void Dispose(bool disposing)
            {
                if (disposing)
                {
                    Theme.Changed -= ApplyColors;
                    copyTimer.Stop();
                    copyTimer.Dispose();
                    ClearQrBitmap();
                }
                base.Dispose(disposing);
            }
        }
    }
}
