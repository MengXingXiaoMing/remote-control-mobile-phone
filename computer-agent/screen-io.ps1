# ============================================================
# Remote PC Agent - screen capture + input injection helper
# Driven by agent.js via stdin/stdout.
#   stdout : one frame per line, prefixed with "F" (base64 JPEG)
#   stdin  : one JSON command per line
#   stderr : log output
# Keep this file ASCII-only to avoid PowerShell 5 encoding issues.
# ============================================================
param(
    [int]$MaxWidth = 1600,
    [int]$Quality = 55,
    [int]$Fps = 15
)

$ErrorActionPreference = 'Stop'

# Logs go to Node through stderr; make sure non-ASCII text arrives intact.
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

function Write-Log([string]$msg) {
    [Console]::Error.WriteLine("[screen] $msg")
}

Add-Type -AssemblyName System.Drawing
Add-Type -AssemblyName System.Windows.Forms

Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;

[StructLayout(LayoutKind.Sequential)]
public struct KEYBDINPUT {
    public ushort wVk;
    public ushort wScan;
    public uint dwFlags;
    public uint time;
    public IntPtr dwExtraInfo;
}

// INPUT is a tagged union. On x64 the union starts at offset 8 and the
// struct is 40 bytes, which is what SendInput expects.
[StructLayout(LayoutKind.Explicit, Size = 40)]
public struct INPUT {
    [FieldOffset(0)] public uint type;
    [FieldOffset(8)] public KEYBDINPUT ki;
}

public class RemoteInput {
    [DllImport("user32.dll")] public static extern bool SetProcessDPIAware();
    [DllImport("user32.dll")] public static extern bool SetCursorPos(int x, int y);
    [DllImport("user32.dll")] public static extern void mouse_event(uint flags, int dx, int dy, int data, IntPtr extra);
    [DllImport("user32.dll")] public static extern void keybd_event(byte vk, byte scan, uint flags, IntPtr extra);
    [DllImport("user32.dll")] public static extern uint SendInput(uint nInputs, INPUT[] pInputs, int cbSize);

    // GDI screen capture: one StretchBlt does copy + downscale in a single pass,
    // which is ~1.5x faster than CopyFromScreen + DrawImage on 4K displays.
    [DllImport("user32.dll")] public static extern IntPtr GetDC(IntPtr hWnd);
    [DllImport("user32.dll")] public static extern int ReleaseDC(IntPtr hWnd, IntPtr hDC);
    [DllImport("gdi32.dll")] public static extern bool StretchBlt(IntPtr hdcDest, int xDest, int yDest, int wDest, int hDest, IntPtr hdcSrc, int xSrc, int ySrc, int wSrc, int hSrc, uint rop);
    [DllImport("gdi32.dll")] public static extern int SetStretchBltMode(IntPtr hdc, int mode);

    // 控制期间阻止系统息屏 / 睡眠
    [DllImport("kernel32.dll")] public static extern uint SetThreadExecutionState(uint esFlags);

    // 检测当前是否处于锁屏（安全桌面）状态
    [DllImport("user32.dll", SetLastError = true)] public static extern IntPtr OpenInputDesktop(uint dwFlags, bool fInherit, uint dwDesiredAccess);
    [DllImport("user32.dll", SetLastError = true)] public static extern bool CloseDesktop(IntPtr hDesktop);

    public const uint MOVE = 0x0001;
    public const uint LEFTDOWN = 0x0002, LEFTUP = 0x0004;
    public const uint RIGHTDOWN = 0x0008, RIGHTUP = 0x0010;
    public const uint MIDDLEDOWN = 0x0020, MIDDLEUP = 0x0040;
    public const uint WHEEL = 0x0800;
    public const uint KEYUP = 0x0002;
    public const uint UNICODE = 0x0004;

    // Inject a whole string as unicode key events (works for Chinese too).
    public static void TypeText(string text) {
        int size = Marshal.SizeOf(typeof(INPUT));
        foreach (char c in text) {
            INPUT[] down = new INPUT[1];
            down[0].type = 1;
            down[0].ki.wScan = (ushort)c;
            down[0].ki.dwFlags = UNICODE;
            SendInput(1, down, size);

            INPUT[] up = new INPUT[1];
            up[0].type = 1;
            up[0].ki.wScan = (ushort)c;
            up[0].ki.dwFlags = UNICODE | KEYUP;
            SendInput(1, up, size);
        }
    }
}
'@

# Must be called before any screen or cursor call so that all coordinates
# stay in physical pixels on high-DPI displays.
[RemoteInput]::SetProcessDPIAware() | Out-Null

$bounds = [System.Windows.Forms.Screen]::PrimaryScreen.Bounds
$screenW = $bounds.Width
$screenH = $bounds.Height

$dstW = $MaxWidth
if ($dstW -gt $screenW -or $dstW -le 0) { $dstW = $screenW }
$dstH = [int][Math]::Round($screenH * $dstW / $screenW)

Write-Log "physical ${screenW}x${screenH} -> frame ${dstW}x${dstH} fps=$Fps quality=$Quality"

$dstBmp = New-Object System.Drawing.Bitmap $dstW, $dstH
$dstG = [System.Drawing.Graphics]::FromImage($dstBmp)

# Screen DC is grabbed once and reused for every frame.
$screenDc = [RemoteInput]::GetDC([IntPtr]::Zero)

$codec = [System.Drawing.Imaging.ImageCodecInfo]::GetImageEncoders() |
    Where-Object { $_.MimeType -eq 'image/jpeg' } | Select-Object -First 1
$encParams = New-Object System.Drawing.Imaging.EncoderParameters 1
$encParams.Param[0] = New-Object System.Drawing.Imaging.EncoderParameter(
    [System.Drawing.Imaging.Encoder]::Quality, [int64]$Quality)

$stdin = New-Object System.IO.StreamReader(
    [Console]::OpenStandardInput(), [System.Text.Encoding]::UTF8)
$stdout = [Console]::OpenStandardOutput()
$msBuf = New-Object System.IO.MemoryStream

# Mouse button name -> (down flag, up flag)
$buttonFlags = @{
    'l' = @([RemoteInput]::LEFTDOWN, [RemoteInput]::LEFTUP)
    'r' = @([RemoteInput]::RIGHTDOWN, [RemoteInput]::RIGHTUP)
    'm' = @([RemoteInput]::MIDDLEDOWN, [RemoteInput]::MIDDLEUP)
}

# Commands arrive with frame coordinates; convert to physical screen pixels.
function Set-Pointer($x, $y) {
    $sx = [int]($x * $screenW / $dstW)
    $sy = [int]($y * $screenH / $dstH)
    if ($sx -lt 0) { $sx = 0 }
    if ($sy -lt 0) { $sy = 0 }
    if ($sx -ge $screenW) { $sx = $screenW - 1 }
    if ($sy -ge $screenH) { $sy = $screenH - 1 }
    [RemoteInput]::SetCursorPos($sx, $sy) | Out-Null
}

function Invoke-Command([string]$line) {
    $o = ConvertFrom-Json $line
    switch ($o.c) {
        'mv' {
            Set-Pointer $o.x $o.y
        }
        'click' {
            if ($null -ne $o.x) { Set-Pointer $o.x $o.y }
            $b = 'l'
            if ($o.b) { $b = [string]$o.b }
            $f = $buttonFlags[$b]
            [RemoteInput]::mouse_event($f[0], 0, 0, 0, [IntPtr]::Zero)
            [RemoteInput]::mouse_event($f[1], 0, 0, 0, [IntPtr]::Zero)
        }
        'down' {
            if ($null -ne $o.x) { Set-Pointer $o.x $o.y }
            $b = 'l'
            if ($o.b) { $b = [string]$o.b }
            $f = $buttonFlags[$b]
            [RemoteInput]::mouse_event($f[0], 0, 0, 0, [IntPtr]::Zero)
        }
        'up' {
            if ($null -ne $o.x) { Set-Pointer $o.x $o.y }
            $b = 'l'
            if ($o.b) { $b = [string]$o.b }
            $f = $buttonFlags[$b]
            [RemoteInput]::mouse_event($f[1], 0, 0, 0, [IntPtr]::Zero)
        }
        'wheel' {
            # Positive = scroll up, negative = scroll down
            $d = [int]$o.d
            [RemoteInput]::mouse_event([RemoteInput]::WHEEL, 0, 0, $d, [IntPtr]::Zero)
        }
        'key' {
            $vk = [byte]$o.vk
            if ($o.a -eq 'down') {
                [RemoteInput]::keybd_event($vk, 0, 0, [IntPtr]::Zero)
            } else {
                [RemoteInput]::keybd_event($vk, 0, [RemoteInput]::KEYUP, [IntPtr]::Zero)
            }
        }
        'text' {
            [RemoteInput]::TypeText([string]$o.t)
        }
        'awake' {
            # 控制期间保持屏幕常亮，断开后恢复系统原本的息屏策略
            $ES_CONTINUOUS = [uint32]2147483648
            if ($o.on) {
                [RemoteInput]::SetThreadExecutionState($ES_CONTINUOUS -bor [uint32]3) | Out-Null
                Write-Log "keep awake ON"
            } else {
                [RemoteInput]::SetThreadExecutionState($ES_CONTINUOUS) | Out-Null
                Write-Log "keep awake OFF"
            }
        }
        'cfg' {
            # 运行时调整画质：分辨率变了就重建位图，质量/帧率直接生效
            if ($null -ne $o.maxWidth) {
                $newW = [int]$o.maxWidth
                if ($newW -gt 0 -and $newW -ne $script:dstW) {
                    $script:dstW = [Math]::Min($newW, $screenW)
                    $script:dstH = [int][Math]::Round($screenH * $script:dstW / $screenW)
                    $script:dstG.Dispose()
                    $script:dstBmp.Dispose()
                    $script:dstBmp = New-Object System.Drawing.Bitmap $script:dstW, $script:dstH
                    $script:dstG = [System.Drawing.Graphics]::FromImage($script:dstBmp)
                    $script:lastFrameHash = ''
                }
            }
            if ($null -ne $o.quality) {
                $q = [int]$o.quality
                if ($q -ge 1 -and $q -le 100) {
                    $script:encParams.Param[0] = New-Object System.Drawing.Imaging.EncoderParameter(
                        [System.Drawing.Imaging.Encoder]::Quality, [int64]$q)
                }
            }
            if ($null -ne $o.fps) {
                $f = [int]$o.fps
                if ($f -ge 1 -and $f -le 60) {
                    $script:frameInterval = 1000.0 / $f
                }
            }
            Write-Log "quality changed: ${script:dstW}x${script:dstH} q=$($o.quality) fps=$($o.fps)"
        }
        default {
            Write-Log "unknown command: $($o.c)"
        }
    }
}

$frameInterval = 1000.0 / [Math]::Max(1, $Fps)
$nextFrame = [DateTime]::Now
$frames = 0
$pending = $stdin.ReadLineAsync()

# 锁屏检测：锁屏后画面会停在最后一帧，需要让控制端知道
$lastLockCheckMs = [Environment]::TickCount64
$screenLocked = $false

# 重复帧去重：画面没变化就不重复发送，网络差时能省下大量带宽
$md5 = [System.Security.Cryptography.MD5]::Create()
$lastFrameHash = ''
$lastSendMs = [Environment]::TickCount64

while ($true) {
    # Drain every queued command before the next capture.
    while ($null -ne $pending -and $pending.IsCompleted) {
        $line = $null
        try { $line = $pending.Result } catch { $line = $null }
        if ($null -eq $line) {
            [RemoteInput]::ReleaseDC([IntPtr]::Zero, $screenDc) | Out-Null
            Write-Log "stdin closed, exit"
            exit 0
        }
        if ($line.Trim().Length -gt 0) {
            try { Invoke-Command $line.Trim() } catch { Write-Log "command failed: $($_.Exception.Message)" }
        }
        $pending = $stdin.ReadLineAsync()
    }

    if (([Environment]::TickCount64 - $lastLockCheckMs) -ge 2000) {
        $lastLockCheckMs = [Environment]::TickCount64
        $isLocked = $false
        $desk = [RemoteInput]::OpenInputDesktop(0, $false, 0x0001)
        if ($desk -eq [IntPtr]::Zero) {
            $isLocked = $true
        } else {
            [RemoteInput]::CloseDesktop($desk) | Out-Null
        }
        if ($isLocked -ne $screenLocked) {
            $screenLocked = $isLocked
            if ($isLocked) { Write-Log "SCREEN_LOCKED" } else { Write-Log "SCREEN_UNLOCKED" }
        }
    }

    try {
        $hdc = $dstG.GetHdc()
        [RemoteInput]::SetStretchBltMode($hdc, 3) | Out-Null
        [RemoteInput]::StretchBlt($hdc, 0, 0, $dstW, $dstH, $screenDc,
            $bounds.X, $bounds.Y, $screenW, $screenH, 0x00CC0020) | Out-Null
        $dstG.ReleaseHdc($hdc)
        $msBuf.SetLength(0)
        $dstBmp.Save($msBuf, $codec, $encParams)
        $bytes = $msBuf.ToArray()

        # 只有画面真的变了才发；静止超过 3 秒补发一帧，避免控制端以为卡死
        $hash = [BitConverter]::ToString($md5.ComputeHash($bytes))
        $nowMs = [Environment]::TickCount64
        if ($hash -ne $lastFrameHash -or ($nowMs - $lastSendMs) -ge 3000) {
            $lastFrameHash = $hash
            $lastSendMs = $nowMs
            $b64 = [Convert]::ToBase64String($bytes)
            $buf = [System.Text.Encoding]::ASCII.GetBytes("F$b64`n")
            $stdout.Write($buf, 0, $buf.Length)
            $stdout.Flush()
            $frames++
        }
    } catch {
        Write-Log "capture failed: $($_.Exception.Message)"
    }

    $now = [DateTime]::Now
    $wait = ($nextFrame - $now).TotalMilliseconds
    if ($wait -gt 0) { Start-Sleep -Milliseconds ([int]$wait) }
    $nextFrame = $nextFrame.AddMilliseconds($frameInterval)
    if ($nextFrame -lt [DateTime]::Now) { $nextFrame = [DateTime]::Now.AddMilliseconds($frameInterval) }
}
