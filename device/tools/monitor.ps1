# Live view of what the box says on its serial port. Type a command (status, ls, vol 20, ...)
# and press Enter to send it; what you type shows only once you press Enter. Ctrl-C ends.
#   -First "status"   a command to send straight away
#
# Only one program can hold the serial port, and flashing the box needs it. While a file named
# .monitor-pause lies next to this script, the view lets go of the port and waits; when the file
# is gone it takes the port back. So a flash goes: make the file, flash, delete the file.
param([string]$Port = "COM5", [string]$First = "status")
$pauseFile = Join-Path $PSScriptRoot ".monitor-pause"
function Open-Box {
    $p = New-Object System.IO.Ports.SerialPort $Port, 115200
    $p.DtrEnable = $false
    $p.RtsEnable = $false
    $p.NewLine = "`n"
    $p.Open()
    return $p
}
$sp = Open-Box
$line = ""
try {
    if ($First) {
        [Console]::Out.WriteLine(">>> $First")
        $sp.WriteLine($First)
    }
    while ($true) {
        if (Test-Path -LiteralPath $pauseFile) {
            $sp.Close()
            [Console]::Out.WriteLine("--- the serial port is lent out (the box is being flashed) ---")
            while (Test-Path -LiteralPath $pauseFile) { Start-Sleep -Milliseconds 300 }
            for ($try = 0; $try -lt 20; $try++) {
                try { $sp = Open-Box; break } catch { Start-Sleep -Milliseconds 500 }
            }
            [Console]::Out.WriteLine("--- back ---")
            continue
        }
        $text = $sp.ReadExisting()
        if ($text) { [Console]::Out.Write($text) }
        while ([Console]::KeyAvailable) {
            $key = [Console]::ReadKey($true)
            if ($key.Key -eq [ConsoleKey]::Enter) {
                [Console]::Out.WriteLine(">>> $line")
                $sp.WriteLine($line)
                $line = ""
            } elseif ($key.Key -eq [ConsoleKey]::Backspace) {
                if ($line.Length -gt 0) { $line = $line.Substring(0, $line.Length - 1) }
            } elseif ([int]$key.KeyChar -ge 32) {
                $line += $key.KeyChar
            }
        }
        Start-Sleep -Milliseconds 30
    }
} finally {
    if ($sp.IsOpen) { $sp.Close() }
}
