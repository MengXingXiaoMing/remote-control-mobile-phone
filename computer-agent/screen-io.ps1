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
    [int]$Fps = 15,
    [switch]$NoCapture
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
    [DllImport("user32.dll")] public static extern uint MapVirtualKey(uint uCode, uint uMapType);

    // GDI screen capture: one StretchBlt does copy + downscale in a single pass,
    // which is ~1.5x faster than CopyFromScreen + DrawImage on 4K displays.
    [DllImport("user32.dll")] public static extern IntPtr GetDC(IntPtr hWnd);
    [DllImport("user32.dll")] public static extern int ReleaseDC(IntPtr hWnd, IntPtr hDC);
    [DllImport("gdi32.dll")] public static extern bool StretchBlt(IntPtr hdcDest, int xDest, int yDest, int wDest, int hDest, IntPtr hdcSrc, int xSrc, int ySrc, int wSrc, int hSrc, uint rop);
    [DllImport("gdi32.dll")] public static extern int SetStretchBltMode(IntPtr hdc, int mode);

    // 控制期间阻止系统息屏 / 睡眠
    [DllImport("kernel32.dll")] public static extern uint SetThreadExecutionState(uint esFlags);

    public const uint MOVE = 0x0001;
    public const uint LEFTDOWN = 0x0002, LEFTUP = 0x0004;
    public const uint RIGHTDOWN = 0x0008, RIGHTUP = 0x0010;
    public const uint MIDDLEDOWN = 0x0020, MIDDLEUP = 0x0040;
    public const uint WHEEL = 0x0800;
    public const uint KEYUP = 0x0002;
    public const uint UNICODE = 0x0004;
    public const uint EXTENDEDKEY = 0x0001;
    public const uint SCANCODE = 0x0008;

    // Relative mouse movement for games/camera control (absolute SetCursorPos is
    // ignored by games that use raw input or pointer lock).
    public static void MoveRelative(int dx, int dy) {
        if (dx == 0 && dy == 0) return;
        mouse_event(MOVE, dx, dy, 0, IntPtr.Zero);
    }

    public static bool IsExtendedKey(ushort vk) {
        if (vk >= 0x21 && vk <= 0x28) return true; // PgUp/PgDn/End/Home/Arrows
        if (vk == 0x2D || vk == 0x2E || vk == 0x2C || vk == 0x2F || vk == 0x90) return true;
        if (vk == 0xA3 || vk == 0xA5 || vk == 0x5B || vk == 0x5C || vk == 0x6F) return true;
        return false;
    }

    // Send a key with its real scan code so games reading raw input/DirectInput
    // receive it (KEYEVENTF_UNICODE text injection is ignored by games).
    public static void SendKeyScan(ushort vk, bool down) {
        uint scan = MapVirtualKey(vk, 0);
        if (scan == 0) {
            keybd_event((byte)vk, 0, down ? 0u : KEYUP, IntPtr.Zero);
            return;
        }
        INPUT[] inp = new INPUT[1];
        inp[0].type = 1;
        inp[0].ki.wVk = 0;
        inp[0].ki.wScan = (ushort)scan;
        uint flags = SCANCODE;
        if (IsExtendedKey(vk)) flags |= EXTENDEDKEY;
        if (!down) flags |= KEYUP;
        inp[0].ki.dwFlags = flags;
        SendInput(1, inp, Marshal.SizeOf(typeof(INPUT)));
    }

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
        'rmv' {
            $dx = [int]$o.dx
            $dy = [int]$o.dy
            [RemoteInput]::MoveRelative($dx, $dy)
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
            $vk = [int]$o.vk
            if ($vk -gt 0 -and $vk -le 254) {
                [RemoteInput]::SendKeyScan([uint16]$vk, ($o.a -ne 'up'))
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
            # Runtime quality update: only the JPEG capture mode rebuilds the bitmap.
            # In NoCapture (ffmpeg H.264) mode dstW/dstH are still updated so that
            # input coordinates keep mapping correctly.
            if ($null -ne $o.maxWidth) {
                $newW = [int]$o.maxWidth
                if ($newW -gt 0 -and $newW -ne $script:dstW) {
                    $script:dstW = [Math]::Min($newW, $screenW)
                    $script:dstH = [int][Math]::Round($screenH * $script:dstW / $screenW)
                    if (-not $NoCapture -and $null -ne $script:dstBmp) {
                        $script:dstG.Dispose()
                        $script:dstBmp.Dispose()
                        $script:dstBmp = New-Object System.Drawing.Bitmap $script:dstW, $script:dstH
                        $script:dstG = [System.Drawing.Graphics]::FromImage($script:dstBmp)
                    }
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
$skipped = 0
$lastFrameHash = ''
$lastSendTicks = 0

# 画面没变化时不再重复发送，省下带宽给真正变化的帧（至少每 1 秒补一帧保底）
$KEEPALIVE_SEC = 1.0
$md5 = [System.Security.Cryptography.MD5]::Create()

# Input-only mode (used when agent.js lets ffmpeg do the H.264 capture):
# skip the capture loop and only serve stdin input commands.
if ($NoCapture) {
    while ($true) {
        $line = $null
        try { $line = $stdin.ReadLine() } catch { $line = $null }
        if ($null -eq $line) {
            [RemoteInput]::ReleaseDC([IntPtr]::Zero, $screenDc) | Out-Null
            Write-Log "stdin closed, exit"
            exit 0
        }
        if ($line.Trim().Length -gt 0) {
            try { Invoke-Command $line.Trim() } catch { Write-Log "command failed: $($_.Exception.Message)" }
        }
    }
}

$pending = $stdin.ReadLineAsync()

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

    try {
        $hdc = $dstG.GetHdc()
        [RemoteInput]::SetStretchBltMode($hdc, 3) | Out-Null
        [RemoteInput]::StretchBlt($hdc, 0, 0, $dstW, $dstH, $screenDc,
            $bounds.X, $bounds.Y, $screenW, $screenH, 0x00CC0020) | Out-Null
        $dstG.ReleaseHdc($hdc)
        # 每帧新建流：复用旧流时 Save 会抛异常，导致整帧被吞掉
        $ms = New-Object System.IO.MemoryStream
        $dstBmp.Save($ms, $codec, $encParams)
        $bytes = $ms.ToArray()
        $ms.Dispose()

        # 用 JPEG 内容哈希判断画面是否变化，内容不变就不发
        $hash = [Convert]::ToBase64String($md5.ComputeHash($bytes))
        $nowTicks = [DateTime]::Now.Ticks
        $idleSec = ($nowTicks - $lastSendTicks) / 10000000.0
        if ($hash -eq $lastFrameHash -and $idleSec -lt $KEEPALIVE_SEC) {
            $skipped++
        } else {
            $lastFrameHash = $hash
            $lastSendTicks = $nowTicks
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
