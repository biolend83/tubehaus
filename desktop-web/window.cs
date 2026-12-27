// TubeHaus's window on Windows: the pages of app.py in WebView2, the browser engine Windows already has.
// Built with the compiler that comes with Windows (build.ps1), so C# 5.
using System;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

class TubeHausWindow : Form {
    [DllImport("dwmapi.dll")] static extern int DwmSetWindowAttribute(IntPtr h, int what, ref int value, int size);
    [DllImport("user32.dll")] static extern bool SetForegroundWindow(IntPtr h);
    [DllImport("user32.dll")] static extern bool ShowWindow(IntPtr h, int how);
    [DllImport("user32.dll")] static extern bool SetWindowPos(IntPtr h, IntPtr after, int x, int y, int w, int ht, uint flags);
    [DllImport("user32.dll")] static extern int GetSystemMetricsForDpi(int what, uint dpi);
    [DllImport("user32.dll")] static extern uint GetDpiForWindow(IntPtr h);

    static readonly string Here = AppDomain.CurrentDomain.BaseDirectory;
    static readonly string Data = Environment.GetEnvironmentVariable("TUBEHAUS_DATA")
        ?? Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "TubeHaus Next");
    static readonly Color Back = Color.FromArgb(15, 15, 15);
    readonly WebView2 web = new WebView2();
    readonly string open;
    Cover cover;
    class Cover : Control {
        readonly Icon icon;
        public Cover(Icon i) { icon = new Icon(i, 256, 256); SetStyle(ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.UserPaint | ControlStyles.ResizeRedraw, true); }
        protected override void OnPaint(PaintEventArgs e) {
            int s = Math.Max(72, Height / 9);
            e.Graphics.InterpolationMode = System.Drawing.Drawing2D.InterpolationMode.HighQualityBicubic;
            using (Bitmap b = icon.ToBitmap()) e.Graphics.DrawImage(b, (Width - s) / 2, (Height - s) / 2, s, s);
        }
    }
    Process server;
    int port;
    string key, origin;
    Rectangle before;
    FormWindowState beforeState;

    TubeHausWindow(string link) {
        open = link;
        Text = "TubeHaus";
        BackColor = Back;
        AutoScaleMode = AutoScaleMode.Dpi;
        MinimumSize = new Size(480, 360);
        StartPosition = FormStartPosition.CenterScreen;
        Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
        Place();
        web.Dock = DockStyle.Fill;
        web.DefaultBackgroundColor = Back;
        Controls.Add(web);
        cover = new Cover(Icon) { Dock = DockStyle.Fill, BackColor = Back };         // the house, until the page is there
        Controls.Add(cover);
        cover.BringToFront();
        int dark = 1;
        DwmSetWindowAttribute(Handle, 20, ref dark, 4);
        SetWindowPos(Handle, IntPtr.Zero, 0, 0, 0, 0, 0x37);       // the frame again, now without a title bar
        SizeChanged += (s, e) => { Edge(); Tell(); };
        Edge();
        Load += async (s, e) => { try { await Start(); } catch (Exception x) { Failed(x); } };
        FormClosing += (s, e) => { Keep(); };
        FormClosed += (s, e) => { web.Dispose(); Stop(); };       // the browser's processes go with the window
        if (Test) { ShowInTaskbar = false; StartPosition = FormStartPosition.Manual; WindowState = FormWindowState.Normal; Bounds = new Rectangle(-6000, 0, 1920, 1080); }
    }
    // for measuring while someone uses the computer: beside the screen, and never in front
    static readonly bool Test = Environment.GetEnvironmentVariable("TUBEHAUS_TEST") != null;
    protected override bool ShowWithoutActivation { get { return Test; } }

    // ---- no title bar: the page's own bar moves the window (desk.css), its buttons are the page's (desk.js). The
    // frame stays, for the shadow, the edges to pull and Windows' snapping
    bool FullScreen { get { return FormBorderStyle == FormBorderStyle.None; } }
    int EdgeHeight { get { uint d = GetDpiForWindow(Handle); return GetSystemMetricsForDpi(33, d) + GetSystemMetricsForDpi(92, d); } }
    void Edge() { Padding = new Padding(0, FullScreen || WindowState == FormWindowState.Maximized ? 0 : 4, 0, 0); }     // a line to pull at the top
    void Tell() { if (web.CoreWebView2 != null) web.CoreWebView2.PostWebMessageAsString(WindowState == FormWindowState.Maximized ? "max" : "normal"); }
    protected override void WndProc(ref Message m) {
        if (m.Msg == 0x83 && m.WParam != IntPtr.Zero && !FullScreen) {              // WM_NCCALCSIZE
            int top = Marshal.ReadInt32(m.LParam, 4);
            base.WndProc(ref m);
            Marshal.WriteInt32(m.LParam, 4, top + (WindowState == FormWindowState.Maximized || IsZoomed(Handle) ? EdgeHeight : 0));
            m.Result = IntPtr.Zero;
            return;
        }
        if (m.Msg == 0x84 && !FullScreen && WindowState == FormWindowState.Normal) {  // WM_NCHITTEST
            base.WndProc(ref m);
            Point p = PointToClient(new Point(m.LParam.ToInt32()));
            if (p.Y >= 0 && p.Y < 6) m.Result = (IntPtr)(p.X < 12 ? 13 : p.X > ClientSize.Width - 12 ? 14 : 12);
            return;
        }
        base.WndProc(ref m);
    }
    [DllImport("user32.dll")] static extern bool IsZoomed(IntPtr h);

    // ---- where the window was
    string PlaceFile { get { return Path.Combine(Data, "window.txt"); } }
    void Place() {
        Rectangle area = Screen.PrimaryScreen.WorkingArea;
        Size = new Size(area.Width * 4 / 5, area.Height * 4 / 5);
        try {
            string[] p = File.ReadAllText(PlaceFile).Split(' ');
            Rectangle r = new Rectangle(int.Parse(p[0]), int.Parse(p[1]), int.Parse(p[2]), int.Parse(p[3]));
            foreach (Screen sc in Screen.AllScreens)
                if (sc.WorkingArea.Contains(r.X + r.Width / 2, r.Y + 20)) { StartPosition = FormStartPosition.Manual; Bounds = r; break; }
            if (p[4] == "1") WindowState = FormWindowState.Maximized;
        } catch { }
    }
    void Keep() {
        if (Test) return;
        try {
            bool full = FormBorderStyle == FormBorderStyle.None;
            Rectangle r = full ? before : WindowState == FormWindowState.Normal ? Bounds : RestoreBounds;
            bool max = (full ? beforeState : WindowState) == FormWindowState.Maximized;
            File.WriteAllText(PlaceFile, r.X + " " + r.Y + " " + r.Width + " " + r.Height + " " + (max ? "1" : "0"));
        } catch { }
    }

    // ---- the server beside it, for this window alone
    static int FreePort() {
        TcpListener l = new TcpListener(IPAddress.Loopback, 0);
        l.Start();
        int p = ((IPEndPoint)l.LocalEndpoint).Port;
        l.Stop();
        return p;
    }
    void Serve() {
        Directory.CreateDirectory(Data);
        byte[] b = new byte[24];
        using (RandomNumberGenerator r = RandomNumberGenerator.Create()) r.GetBytes(b);
        key = BitConverter.ToString(b).Replace("-", "");
        // the same port every time when it is free: what the page keeps in the browser belongs to its address
        int kept;
        string portFile = Path.Combine(Data, "port.txt");
        port = File.Exists(portFile) && int.TryParse(File.ReadAllText(portFile), out kept) && Free(kept) ? kept : FreePort();
        File.WriteAllText(portFile, port.ToString());
        origin = "http://127.0.0.1:" + port;
        ProcessStartInfo i = new ProcessStartInfo(Path.Combine(Here, "py", "python.exe"),
            "\"" + Path.Combine(Here, "app.py") + "\" " + port + " " + key + " \"" + Path.Combine(Data, "library") + "\"");
        i.UseShellExecute = false;
        i.CreateNoWindow = true;
        i.RedirectStandardInput = true;          // held open: when this window is gone, so is the server
        i.RedirectStandardOutput = i.RedirectStandardError = true;
        i.WorkingDirectory = Here;
        i.EnvironmentVariables["PYTHONUTF8"] = "1";
        server = Process.Start(i);
        string log = Path.Combine(Data, "log.txt");
        File.WriteAllText(log, "");
        DataReceivedEventHandler keep = (s, e) => { if (e.Data != null) lock (log) try { if (new FileInfo(log).Length < 2000000) File.AppendAllText(log, e.Data + "\r\n"); } catch { } };
        server.OutputDataReceived += keep; server.ErrorDataReceived += keep;
        server.BeginOutputReadLine(); server.BeginErrorReadLine();
    }
    static bool Free(int p) { try { TcpListener l = new TcpListener(IPAddress.Loopback, p); l.Start(); l.Stop(); return true; } catch { return false; } }
    void Stop() { try { server.StandardInput.Close(); if (!server.WaitForExit(1500)) server.Kill(); } catch { } }
    async Task<bool> Up() {
        for (int n = 0; n < 300; n++) {
            if (server.HasExited) return false;
            try { using (TcpClient c = new TcpClient()) { await c.ConnectAsync(IPAddress.Loopback, port); return true; } } catch { }
            await Task.Delay(30);
        }
        return false;
    }

    async Task Start() {
        Serve();
        CoreWebView2EnvironmentOptions o = new CoreWebView2EnvironmentOptions("--autoplay-policy=no-user-gesture-required" + (Test ? " --disable-features=CalculateNativeWinOcclusion --remote-debugging-port=9333" : ""));
        Task<CoreWebView2Environment> env = CoreWebView2Environment.CreateAsync(null, Path.Combine(Data, "webview"), o);
        Task<bool> up = Up();
        await web.EnsureCoreWebView2Async(await env);
        CoreWebView2Settings st = web.CoreWebView2.Settings;
        st.AreDevToolsEnabled = Environment.GetEnvironmentVariable("TUBEHAUS_DEV") != null;
        st.IsStatusBarEnabled = false;
        st.IsNonClientRegionSupportEnabled = true;               // app-region: drag, in desk.css
        web.CoreWebView2.WebMessageReceived += (s, e) => {
            if (!Mine(e.Source)) return;
            string w = e.TryGetWebMessageAsString();
            if (w == "min") WindowState = FormWindowState.Minimized;
            else if (w == "max") WindowState = WindowState == FormWindowState.Maximized ? FormWindowState.Normal : FormWindowState.Maximized;
            else if (w == "close") Close();
        };
        web.CoreWebView2.NavigationCompleted += (s, e) => { Tell(); if (cover != null) { Controls.Remove(cover); cover.Dispose(); cover = null; } };
        st.IsPasswordAutosaveEnabled = st.IsGeneralAutofillEnabled = false;
        web.CoreWebView2.DocumentTitleChanged += (s, e) => { Text = web.CoreWebView2.DocumentTitle; };
        // links out of TubeHaus open in the browser, not in this window
        web.CoreWebView2.NewWindowRequested += (s, e) => { e.Handled = true; if (Mine(e.Uri)) web.CoreWebView2.Navigate(e.Uri); else Outside(e.Uri); };
        web.CoreWebView2.NavigationStarting += (s, e) => { if (!Mine(e.Uri)) { e.Cancel = true; Outside(e.Uri); } };
        web.CoreWebView2.ContainsFullScreenElementChanged += (s, e) => { Full(web.CoreWebView2.ContainsFullScreenElement); };
        if (!await up) throw new Exception("The TubeHaus server didn't start.");
        web.CoreWebView2.Navigate(origin + "/desk/open?" + key);
        if (open != null) {
            EventHandler<CoreWebView2NavigationCompletedEventArgs> once = null;
            once = (s, e) => { web.CoreWebView2.NavigationCompleted -= once; web.CoreWebView2.Navigate(origin + open); };
            web.CoreWebView2.NavigationCompleted += once;
        }
    }
    bool Mine(string u) { return u.StartsWith(origin + "/", StringComparison.Ordinal) || u.StartsWith("blob:" + origin, StringComparison.Ordinal) || u == "about:blank"; }
    static void Outside(string u) { if (u.StartsWith("https://") || u.StartsWith("http://")) try { Process.Start(u); } catch { } }

    void Full(bool on) {
        if (on) {
            before = WindowState == FormWindowState.Normal ? Bounds : RestoreBounds;
            beforeState = WindowState;
            WindowState = FormWindowState.Normal;
            FormBorderStyle = FormBorderStyle.None;
            Bounds = Screen.FromControl(this).Bounds;
        } else {
            FormBorderStyle = FormBorderStyle.Sizable;
            Bounds = before;
            WindowState = beforeState;
        }
        Edge();
    }
    void Failed(Exception x) {
        MessageBox.Show(x.Message + "\n\n" + Path.Combine(Data, "log.txt"), "TubeHaus", MessageBoxButtons.OK, MessageBoxIcon.Error);
        Close();
    }

    // tubehaus:// and YouTube links, as in the app until now
    static string Link(string[] args) {
        foreach (string a in args) {
            System.Text.RegularExpressions.Match m = System.Text.RegularExpressions.Regex.Match(a, @"(?:[?&]v=|youtu\.be/|/shorts/|^tubehaus:/*)([\w-]{11})(?:$|[?&#/])");
            if (m.Success) return "/watch?v=" + m.Groups[1].Value;
        }
        return null;
    }

    [STAThread] static void Main(string[] args) {
        bool first;
        using (Mutex one = new Mutex(true, "TubeHausNext-" + Data.ToLowerInvariant().GetHashCode(), out first)) {
            if (!first) {
                foreach (Process p in Process.GetProcessesByName(Process.GetCurrentProcess().ProcessName))
                    if (p.MainWindowHandle != IntPtr.Zero) { ShowWindow(p.MainWindowHandle, 9); SetForegroundWindow(p.MainWindowHandle); }
                return;
            }
            Application.EnableVisualStyles();
            Application.Run(new TubeHausWindow(Link(args)));
        }
    }
}
