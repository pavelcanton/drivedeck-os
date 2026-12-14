<#
.SYNOPSIS
    XML-safe diagnostic PII redactor shared across 04-diag-and-hotfix.ps1 and UI dump capture
    (SEC-019, BUG-081, FEAT-004). Uses bracketed [REDACTED_*] tokens (zero unescaped '<') so
    redacted window_dump.xml stays well-formed XML, and covers serials, SSIDs, GPS (dot & ru_RU
    comma & JSON & mLatitude/mLongitude), MAC/BSSID, IPv4-mapped IPv6, IPv6, IPv4, media titles/
    queueTitle, emails, phone numbers, and auth/API tokens.
#>

function Protect-DiagTextPii {
    param(
        [AllowEmptyString()][AllowNull()][string]$Text,
        [AllowEmptyString()][AllowNull()][string]$Serial = ""
    )
    if ([string]::IsNullOrEmpty($Text)) {
        return ""
    }
    $out = $Text

    # 1. Explicit ADB serial (case-insensitive) and case-variant device serial properties (quote-preserving for XML safety)
    if (-not [string]::IsNullOrWhiteSpace($Serial)) {
        $trimmedSerial = $Serial.Trim()
        $out = [regex]::Replace(
            $out,
            [regex]::Escape($trimmedSerial),
            '[REDACTED_SERIAL]',
            [System.Text.RegularExpressions.RegexOptions]::IgnoreCase
        )
    }
    $serialPropKeys = 'ro(?:\.boot)?\.serialno|ril\.serialnumber|sys\.serialnumber|gsm\.sn1'
    $out = [regex]::Replace($out, '(?mi)(\[(?:' + $serialPropKeys + ')\]\s*:\s*\[)([^\]\r\n]+)(\])', '$1[REDACTED_SERIAL]$3')
    $out = [regex]::Replace($out, '(?mi)(\b(?:' + $serialPropKeys + ')\s*[:=]\s*)"[^"\r\n]*"', '$1"[REDACTED_SERIAL]"')
    $out = [regex]::Replace($out, '(?mi)(\b(?:' + $serialPropKeys + ')\s*[:=]\s*)''[^''\r\n]*''', '$1''[REDACTED_SERIAL]''')
    $out = [regex]::Replace($out, '(?mi)(\b(?:' + $serialPropKeys + ')\s*[:=]\s*)(?!")(?!'')(?!\[REDACTED_)[^\s,;\r\n"''<>\]\}]+', '$1[REDACTED_SERIAL]')

    # 2. Auth headers, JWTs, API keys, passwords, cookies, and JSON secret fields
    $out = [regex]::Replace($out, '(?i)(\bAuthorization\s*[:=]\s*)"[^"\r\n]*"', '$1"[REDACTED_TOKEN]"')
    $out = [regex]::Replace($out, '(?i)(\bAuthorization\s*[:=]\s*)''[^''\r\n]*''', '$1''[REDACTED_TOKEN]''')
    $out = [regex]::Replace($out, '(?i)(\bAuthorization\s*[:=]\s*(?:Bearer|Basic|Token)\s+)[^\s"'',;\r\n<>]+', '$1[REDACTED_TOKEN]')
    $out = [regex]::Replace($out, '(?i)(\bBearer\s+)[A-Za-z0-9._~+/=-]{8,}', '$1[REDACTED_TOKEN]')
    $out = [regex]::Replace($out, '\beyJ[A-Za-z0-9_-]{6,}\.eyJ[A-Za-z0-9_-]{6,}\.[A-Za-z0-9_-]{6,}\b', '[REDACTED_TOKEN]')
    $out = [regex]::Replace($out, '(?i)("(?:access_?token|refresh_?token|id_?token|auth_?token|api_?key|apikey|token|client_?secret|secret|password|passwd|session_?id|authorization)"\s*:\s*)"[^"\r\n]*"', '$1"[REDACTED_TOKEN]"')
    # Preserve quotes on XML/key=value attributes and never clobber Android uiautomator boolean password="false"/"true"
    $secretKeys = 'access_?token|refresh_?token|id_?token|auth_?token|api_?key|apikey|token|client_?secret|secret|passwd|set-cookie|cookie'
    $out = [regex]::Replace($out, '(?i)(\b(?:' + $secretKeys + ')\s*[:=]\s*)"[^"\r\n]*"', '$1"[REDACTED_TOKEN]"')
    $out = [regex]::Replace($out, '(?i)(\bpassword\s*[:=]\s*)"(?!(?:true|false)")[^"\r\n]*"', '$1"[REDACTED_TOKEN]"')
    $out = [regex]::Replace($out, '(?i)(\b(?:' + $secretKeys + ')\s*[:=]\s*)''[^''\r\n]*''', '$1''[REDACTED_TOKEN]''')
    $out = [regex]::Replace($out, '(?i)(\bpassword\s*[:=]\s*)''(?!(?:true|false)'')[^''\r\n]*''', '$1''[REDACTED_TOKEN]''')
    $out = [regex]::Replace($out, '(?i)(\b(?:' + $secretKeys + '|password)\s*[:=]\s*)(?!(?:true|false)(?=[\s,;&\r\n"''<>\]\}]|$))(?!")(?!'')(?!\[REDACTED_)[^\s,;&\r\n"''<>\]\}]+', '$1[REDACTED_TOKEN]')

    # 3. Wi-Fi SSIDs (JSON and quoted XML-safe forms; unquoted multi-word SSIDs run in Step 11 after GPS/MAC/IP redaction)
    $ssidKeys = 'ssid|mWifiSsid|wifi_?ssid|current_?ssid|network_?name'
    $out = [regex]::Replace($out, '(?i)("(?:(?:' + $ssidKeys + '))"\s*:\s*)"[^"\r\n]*"', '$1"[REDACTED_SSID]"')
    $out = [regex]::Replace($out, '(?mi)(\b(?:' + $ssidKeys + ')\s*[:=]\s*)"[^"\r\n]*"', '$1"[REDACTED_SSID]"')
    $out = [regex]::Replace($out, '(?mi)(\b(?:' + $ssidKeys + ')\s*[:=]\s*)''[^''\r\n]*''', '$1''[REDACTED_SSID]''')

    # 4. Media metadata titles / descriptions / artists / albums / queueTitle (quote-preserving XML-safe, non-greedy)
    $mediaMetaKeys = 'android\.media\.metadata\.(?:TITLE|DISPLAY_TITLE|DISPLAY_SUBTITLE|ARTIST|ALBUM|ALBUM_ARTIST|AUTHOR|WRITER|COMPOSER)'
    $out = [regex]::Replace($out, '(?mi)(' + $mediaMetaKeys + '\s*[:=]\s*)"[^"\r\n]*"', '$1"[REDACTED_MEDIA]"')
    $out = [regex]::Replace($out, '(?mi)(' + $mediaMetaKeys + '\s*[:=]\s*)''[^''\r\n]*''', '$1''[REDACTED_MEDIA]''')
    $out = [regex]::Replace($out, '(?mi)(' + $mediaMetaKeys + '\s*[:=]\s*)(?!")(?!'')(?!\[REDACTED_)[^\r\n"<>]+', '$1[REDACTED_MEDIA]')
    $out = [regex]::Replace($out, '(?mi)(\bqueueTitle\s*[:=]\s*)"[^"\r\n]*"', '$1"[REDACTED_MEDIA]"')
    $out = [regex]::Replace($out, '(?mi)(\bqueueTitle\s*[:=]\s*)''[^''\r\n]*''', '$1''[REDACTED_MEDIA]''')
    $out = [regex]::Replace($out, '(?mi)(\bqueueTitle\s*[:=]\s*)(?!")(?!'')(?!\[REDACTED_)[^\r\n"<>\}]+', '$1[REDACTED_MEDIA]')
    $out = [regex]::Replace($out, '(?mi)(\bdescription\s*=\s*)"[^"\r\n]*"', '$1"[REDACTED_MEDIA]"')
    $out = [regex]::Replace($out, '(?mi)(\bdescription\s*=\s*)''[^''\r\n]*''', '$1''[REDACTED_MEDIA]''')
    $out = [regex]::Replace($out, '(?mi)(\bdescription\s*=\s*)(?!")(?!'')(?!\[REDACTED_)[^\r\n"<>]+', '$1[REDACTED_MEDIA]')

    # 5. GPS coordinates BEFORE phone numbers so positive-signed dot-decimal latitudes (+55.354968,86.087314) are never split by phone regex
    $out = [regex]::Replace($out, '(?i)("(?:m?(?:lat(?:itude)?|lon(?:gitude)?|lng))"\s*:\s*)(?:"[-+]?\d{1,3}[.,]\d+"|[-+]?\d{1,3}[.,]\d+)', '$1"[REDACTED_GPS]"')
    $out = [regex]::Replace($out, '(?i)(\b(?:m?(?:lat(?:itude)?|lon(?:gitude)?|lng))\s*[:=]\s*)"[-+]?\d{1,3}[.,]\d+"', '$1"[REDACTED_GPS]"')
    $out = [regex]::Replace($out, '(?i)(\b(?:m?(?:lat(?:itude)?|lon(?:gitude)?|lng))\s*[:=]\s*)''[-+]?\d{1,3}[.,]\d+''', '$1''[REDACTED_GPS]''')
    $out = [regex]::Replace($out, '(?i)(\b(?:m?(?:lat(?:itude)?|lon(?:gitude)?|lng))\s*[:=]\s*)[-+]?\d{1,3}[.,]\d+', '$1[REDACTED_GPS]')
    $out = [regex]::Replace($out, '(?i)(Location\[[A-Za-z0-9_]+\s+)[-+]?\d{1,3}[.,]\d+\s*,\s*[-+]?\d{1,3}[.,]\d+', '$1[REDACTED_GPS]')
    $out = [regex]::Replace($out, '(?<![\d.])[-+]?(?:[1-8]?\d\.\d{3,}|90\.0{3,})\s*,\s*[-+]?(?:180\.0{3,}|(?:1[0-7]\d|[1-9]?\d)\.\d{3,})(?![\d.])', '[REDACTED_GPS]')
    $out = [regex]::Replace($out, '(?<![\d,])[-+]?(?:[1-8]?\d,\d{3,}|90,0{3,})\s*[,;]\s*[-+]?(?:180,0{3,}|(?:1[0-7]\d|[1-9]?\d),\d{3,})(?![\d,])', '[REDACTED_GPS]')

    # 6. Emails and phone numbers (quote-preserving XML-safe keyed phone; bare phone excludes signed decimal floats +DD.DDDD)
    $out = [regex]::Replace($out, '(?i)\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b', '[REDACTED_EMAIL]')
    $phoneKeys = 'phone|phoneNumber|tel|msisdn|line1Number|callerId'
    $out = [regex]::Replace($out, '(?i)(\b(?:' + $phoneKeys + ')\s*[:=]\s*)"[^"\r\n]*"', '$1"[REDACTED_PHONE]"')
    $out = [regex]::Replace($out, '(?i)(\b(?:' + $phoneKeys + ')\s*[:=]\s*)''[^''\r\n]*''', '$1''[REDACTED_PHONE]''')
    $out = [regex]::Replace($out, '(?i)(\b(?:' + $phoneKeys + ')\s*[:=]\s*)(?!")(?!'')(?!\[REDACTED_)[^\r\n,;\]\}"''<>]+', '$1[REDACTED_PHONE]')
    $out = [regex]::Replace($out, '(?<!\d)(?!\+\d{1,3}\.\d{3,}(?![\s.-]\d))(?:\+\d{1,3}[\s.-]?\(?\d{2,4}\)?[\s.-]?\d{2,4}[\s.-]?\d{2,4}(?:[\s.-]?\d{2,4})?|\b8[\s.-]?\(\d{3}\)[\s.-]?\d{3}[\s.-]?\d{2}[\s.-]?\d{2}\b)(?!\d)', '[REDACTED_PHONE]')

    # 7. MAC / BSSID addresses (colon or hyphen separated)
    $out = [regex]::Replace($out, '\b[0-9A-Fa-f]{2}(?:[:-][0-9A-Fa-f]{2}){5}\b', '[REDACTED_MAC]')

    # 8. IPv4-mapped / IPv4-embedded IPv6 (uncompressed, compressed hex-prefix ::, NAT64, optional :port) BEFORE generic IPv6 & IPv4
    $ipv4MappedIpv6Pattern = '(?i)(?<![A-Za-z0-9_\]\):])(?:(?:[0-9A-Fa-f]{1,4}:){6}|(?:[0-9A-Fa-f]{1,4}:){1,5}:(?:[0-9A-Fa-f]{1,4}:){0,4}|::(?:[0-9A-Fa-f]{1,4}:){0,5})(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)(?:%[A-Za-z0-9_.-]+)?(?![A-Za-z0-9_.])'
    $out = [regex]::Replace($out, $ipv4MappedIpv6Pattern, '[REDACTED_IPV6]')

    # 9. Generic IPv6 addresses (strict boundaries keep C++/PowerShell '::' untouched)
    $ipv6Pattern = '(?i)(?<![A-Za-z0-9_\]\):])(?:(?:[0-9A-Fa-f]{1,4}:){7}[0-9A-Fa-f]{1,4}|(?:[0-9A-Fa-f]{1,4}:){1,7}:|(?:[0-9A-Fa-f]{1,4}:){1,6}:[0-9A-Fa-f]{1,4}|(?:[0-9A-Fa-f]{1,4}:){1,5}(?::[0-9A-Fa-f]{1,4}){1,2}|(?:[0-9A-Fa-f]{1,4}:){1,4}(?::[0-9A-Fa-f]{1,4}){1,3}|(?:[0-9A-Fa-f]{1,4}:){1,3}(?::[0-9A-Fa-f]{1,4}){1,4}|(?:[0-9A-Fa-f]{1,4}:){1,2}(?::[0-9A-Fa-f]{1,4}){1,5}|[0-9A-Fa-f]{1,4}:(?::[0-9A-Fa-f]{1,4}){1,6}|:(?::[0-9A-Fa-f]{1,4}){1,7}|::)(?:%[A-Za-z0-9_.-]+)?(?![A-Za-z0-9_:])'
    $out = [regex]::Replace($out, $ipv6Pattern, '[REDACTED_IPV6]')

    # 10. IPv4 addresses (4 octets 0..255)
    $ipv4Pattern = '(?<![\d.])(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)(?![\d.])'
    $out = [regex]::Replace($out, $ipv4Pattern, '[REDACTED_IP]')

    # 11. Unquoted multi-word Wi-Fi SSIDs (runs AFTER GPS/MAC/IP so trailing coordinates are already [REDACTED_*]; allows internal apostrophes like "Ivan's iPhone")
    $out = [regex]::Replace($out, '(?mi)(\b(?:' + $ssidKeys + ')\s*[:=]\s*)(?!")(?!'')(?!\[REDACTED_)(?:[^\s,;\r\n"<>\]\}]+(?:[ \t]+(?![A-Za-z_][A-Za-z0-9_.-]*\s*[:=])(?!\[REDACTED_)[^\s,;\r\n"<>\]\}]+)*)', '$1[REDACTED_SSID]')

    return $out
}

function Protect-DiagXmlPii {
    param(
        [AllowEmptyString()][AllowNull()][string]$XmlText,
        [AllowEmptyString()][AllowNull()][string]$Serial = ""
    )
    if ([string]::IsNullOrEmpty($XmlText)) {
        return ""
    }
    try {
        $settings = New-Object System.Xml.XmlReaderSettings
        $settings.DtdProcessing = [System.Xml.DtdProcessing]::Prohibit
        $settings.XmlResolver = $null
        $doc = New-Object System.Xml.XmlDocument
        $doc.XmlResolver = $null
        $sr = New-Object System.IO.StringReader($XmlText)
        try {
            $reader = [System.Xml.XmlReader]::Create($sr, $settings)
            try {
                $doc.Load($reader)
            } finally {
                $reader.Close()
            }
        } finally {
            $sr.Dispose()
        }

        $queue = New-Object 'System.Collections.Generic.Queue[System.Xml.XmlNode]'
        $queue.Enqueue($doc.DocumentElement)
        while ($queue.Count -gt 0) {
            $node = $queue.Dequeue()
            if ($null -eq $node) { continue }
            if ($null -ne $node.Attributes) {
                foreach ($attr in $node.Attributes) {
                    if ([string]::IsNullOrEmpty($attr.Value)) { continue }
                    $aName = $attr.Name.ToLowerInvariant()
                    switch -Regex ($aName) {
                        '^(?:ro(?:\.boot)?\.serialno|ril\.serialnumber|sys\.serialnumber|gsm\.sn1|serial|serialno|serialnumber)$' {
                            $attr.Value = '[REDACTED_SERIAL]'
                        }
                        '^(?:access_?token|refresh_?token|id_?token|auth_?token|api_?key|apikey|token|client_?secret|secret|passwd|authorization|set-cookie|cookie|session_?id)$' {
                            $attr.Value = '[REDACTED_TOKEN]'
                        }
                        '^password$' {
                            if ($attr.Value -notmatch '^(?i)(?:true|false)$') {
                                $attr.Value = '[REDACTED_TOKEN]'
                            }
                        }
                        '^(?:ssid|mwifissid|wifi_?ssid|current_?ssid|network_?name)$' {
                            $attr.Value = '[REDACTED_SSID]'
                        }
                        '^(?:m?(?:lat(?:itude)?|lon(?:gitude)?|lng)|long)$' {
                            $attr.Value = '[REDACTED_GPS]'
                        }
                        '^(?:phone|phonenumber|tel|msisdn|line1number|callerid)$' {
                            $attr.Value = '[REDACTED_PHONE]'
                        }
                        '^(?:email|mail|user_?email|account_?email)$' {
                            $attr.Value = '[REDACTED_EMAIL]'
                        }
                        '^(?:bssid|mac|macaddress|bt_?mac)$' {
                            $attr.Value = '[REDACTED_MAC]'
                        }
                        '^(?:queuetitle|description|android\.media\.metadata\..+)$' {
                            $attr.Value = '[REDACTED_MEDIA]'
                        }
                        default {
                            $attr.Value = Protect-DiagTextPii -Text $attr.Value -Serial $Serial
                        }
                    }
                }
            }
            if ($node.NodeType -eq [System.Xml.XmlNodeType]::Text -or $node.NodeType -eq [System.Xml.XmlNodeType]::CDATA) {
                if (-not [string]::IsNullOrEmpty($node.Value)) {
                    $node.Value = Protect-DiagTextPii -Text $node.Value -Serial $Serial
                }
            }
            foreach ($child in $node.ChildNodes) {
                $queue.Enqueue($child)
            }
        }

        $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
        $ms = New-Object System.IO.MemoryStream
        try {
            $ws = New-Object System.Xml.XmlWriterSettings
            $ws.Encoding = $utf8NoBom
            $ws.OmitXmlDeclaration = $false
            $ws.Indent = $false
            $writer = [System.Xml.XmlWriter]::Create($ms, $ws)
            try {
                $doc.Save($writer)
            } finally {
                $writer.Close()
            }
            return $utf8NoBom.GetString($ms.ToArray())
        } finally {
            $ms.Dispose()
        }
    } catch {
        return (Protect-DiagTextPii -Text $XmlText -Serial $Serial)
    }
}
