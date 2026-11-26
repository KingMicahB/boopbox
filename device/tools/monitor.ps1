# Live view of what the box says on its serial port. Type a command (status, ls, vol 20, ...)
# and press Enter to send it; what you type shows only once you press Enter. Ctrl-C ends.
#   -First "status"   a command to send straight away
param([string]$Port = "COM5", [string]$First = "status")
$sp = New-Object System.IO.Ports.SerialPort $Port, 115200
$sp.DtrEnable = $false
$sp.RtsEnable = $false
$sp.NewLine = "`n"
$sp.Open()
$line = ""
try {
    if ($First) {
        [Console]::Out.WriteLine(">>> $First")
        $sp.WriteLine($First)
    }
    while ($true) {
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
    $sp.Close()
}
