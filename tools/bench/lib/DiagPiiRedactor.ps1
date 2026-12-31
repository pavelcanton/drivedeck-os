<#
.SYNOPSIS
    XML-safe diagnostic PII redactor shared across 04-diag-and-hotfix.ps1 and UI dump capture
    (SEC-002, SEC-019, BUG-081, FEAT-004, PERF-011). Uses precompiled linear-time regexes and
    bracketed [REDACTED_*] tokens (zero unescaped '<') so redacted window_dump.xml stays
    well-formed XML, and covers serials, SSIDs, GPS (dot & ru_RU comma & JSON & mLatitude/
    mLongitude), MAC/BSSID, IPv4-mapped IPv6, IPv6, IPv4, media titles/queueTitle, emails,
    Russian/international phone numbers, and auth/API/Cookie/JWT tokens.
#>

$script:DiagRxOpts = [System.Text.RegularExpressions.RegexOptions]::Compiled
$script:DiagRxI = $script:DiagRxOpts -bor [System.Text.RegularExpressions.RegexOptions]::IgnoreCase
$script:DiagRxMI = $script:DiagRxI -bor [System.Text.RegularExpressions.RegexOptions]::Multiline

$script:DiagSerialPropKeys = 'ro(?:\.boot)?\.serialno|ril\.serialnumber|sys\.serialnumber|gsm\.sn1'
$script:DiagSecretKeys = '(?:x[_-])?(?:access[_-]?token|refresh[_-]?token|id[_-]?token|auth[_-]?token|csrf[_-]?token|xsrf[_-]?token|api[_-]?key|session[_-]?id)|apikey|token|client[_-]?secret|secret|passwd|proxy[_-]?authorization'
$script:DiagSsidKeys = 'ssid|mWifiSsid|wifi_?ssid|current_?ssid|network_?name'
$script:DiagMediaMetaKeys = 'android\.media\.metadata\.(?:TITLE|DISPLAY_TITLE|DISPLAY_SUBTITLE|ARTIST|ALBUM|ALBUM_ARTIST|AUTHOR|WRITER|COMPOSER)'
$script:DiagPhoneKeys = 'phone|phoneNumber|tel|msisdn|line1Number|callerId'

# Strictly linear O(N) header detector for Authorization / Proxy-Authorization / Cookie / Set-Cookie (SEC-002):
# A stateful scanner (Protect-DiagAuthCookieHeaders) checks outer XML/JSON string context on the
# current line before the header so raw XML attributes (e.g. Base64 '==' or trailing ';' before
# password="false") and JSON string fields preserve their closing delimiter cleanly, while unquoted
# HTTP/logcat headers and DOM-decoded attribute values redact ALL quoted/escaped/unclosed/key=val
# secrets to end-of-line in a single O(N) pass with zero regex backtracking.
$script:DiagAuthCookieHdrRx = [regex]::new('(?<![A-Za-z0-9_-])(?:(?:Proxy-)?Authorization|(?:Set-)?Cookie)[ \t]*[:=][ \t]*', $script:DiagRxI)

# Precompiled ordered replacement pairs (PERF-011 + SEC-002)
$script:DiagPiiRules = @(
    @{ Rx = [regex]::new('(\[(?:' + $script:DiagSerialPropKeys + ')\]\s*:\s*\[)([^\]\r\n]+)(\])', $script:DiagRxMI); Rep = '$1[REDACTED_SERIAL]$3' }
    @{ Rx = [regex]::new('(\b(?:' + $script:DiagSerialPropKeys + ')\s*[:=]\s*)"[^"\r\n]*"', $script:DiagRxMI); Rep = '$1"[REDACTED_SERIAL]"' }
    @{ Rx = [regex]::new('(\b(?:' + $script:DiagSerialPropKeys + ')\s*[:=]\s*)''[^''\r\n]*''', $script:DiagRxMI); Rep = '$1''[REDACTED_SERIAL]''' }
    @{ Rx = [regex]::new('(\b(?:' + $script:DiagSerialPropKeys + ')\s*[:=]\s*)(?!")(?!'')(?!\[REDACTED_)[^\s,;\r\n"''<>\]\}]+', $script:DiagRxMI); Rep = '$1[REDACTED_SERIAL]' }

    # 2. URL userinfo credentials (scheme://user:pass@host) + JSON & single-quoted dict secret fields, then standalone Bearer/JWT/secret keys
    @{ Rx = [regex]::new('(\b[A-Za-z][A-Za-z0-9+.-]*://)(?!\[REDACTED_TOKEN\]@)[^\s/@"''<>]+:[^\s/"''<>]*@', $script:DiagRxI); Rep = '$1[REDACTED_TOKEN]@' }
    @{ Rx = [regex]::new('("(?:(?:x[_-])?(?:access[_-]?token|refresh[_-]?token|id[_-]?token|auth[_-]?token|csrf[_-]?token|xsrf[_-]?token|api[_-]?key|session[_-]?id)|apikey|token|client[_-]?secret|secret|password|passwd|(?:proxy[_-])?authorization|set-cookie|cookie)"[ \t]*:[ \t]*)"(?>(?:\\[^\r\n]|[^"\\\r\n])*)(?:"|(?=\r|\n|$))', $script:DiagRxI); Rep = '$1"[REDACTED_TOKEN]"' }
    @{ Rx = [regex]::new('(''(?:(?:x[_-])?(?:access[_-]?token|refresh[_-]?token|id[_-]?token|auth[_-]?token|csrf[_-]?token|xsrf[_-]?token|api[_-]?key|session[_-]?id)|apikey|token|client[_-]?secret|secret|password|passwd|(?:proxy[_-])?authorization|set-cookie|cookie)''[ \t]*:[ \t]*)' + "'(?>(?:\\[^\r\n]|[^'\\\r\n])*)(?:'|(?=\r|\n|$))", $script:DiagRxI); Rep = '$1''[REDACTED_TOKEN]''' }
    @{ Rx = [regex]::new('(\bBearer(?>[ \t]+))(?:"(?![ \t]+(?:[A-Za-z_][A-Za-z0-9_.:-]*=|/?>))(?>(?:\\[^\r\n]|[^"\\\r\n])+)(?:"|(?=\r|\n|$))|''(?![ \t]+(?:[A-Za-z_][A-Za-z0-9_.:-]*=|/?>))(?>(?:\\[^\r\n]|[^''\\\r\n])+)(?:''|(?=\r|\n|$))|[A-Za-z0-9._~+/=-]{8,})', $script:DiagRxI); Rep = '$1[REDACTED_TOKEN]' }
    @{ Rx = [regex]::new('(?<![A-Za-z0-9_-])eyJ[A-Za-z0-9_-]{6,}\.eyJ[A-Za-z0-9_-]{6,}\.[A-Za-z0-9_-]{6,}(?![A-Za-z0-9_-])', $script:DiagRxOpts); Rep = '[REDACTED_TOKEN]' }
    @{ Rx = [regex]::new('((?<![A-Za-z0-9_-])(?:' + $script:DiagSecretKeys + ')\s*[:=]\s*)"[^"\r\n]*"', $script:DiagRxI); Rep = '$1"[REDACTED_TOKEN]"' }
    @{ Rx = [regex]::new('(\bpassword\s*[:=]\s*)"(?!(?:true|false)")[^"\r\n]*"', $script:DiagRxI); Rep = '$1"[REDACTED_TOKEN]"' }
    @{ Rx = [regex]::new('((?<![A-Za-z0-9_-])(?:' + $script:DiagSecretKeys + ')\s*[:=]\s*)''[^''\r\n]*''', $script:DiagRxI); Rep = '$1''[REDACTED_TOKEN]''' }
    @{ Rx = [regex]::new('(\bpassword\s*[:=]\s*)''(?!(?:true|false)'')[^''\r\n]*''', $script:DiagRxI); Rep = '$1''[REDACTED_TOKEN]''' }
    @{ Rx = [regex]::new('((?<![A-Za-z0-9_-])(?:' + $script:DiagSecretKeys + '|password)\s*[:=]\s*)(?!(?:true|false)(?=[\s,;&\r\n"''<>\]\}]|$))(?!")(?!'')(?!\[REDACTED_)(?:(?:bearer|basic|token|digest|ntlm|apikey)[ \t]+)?(?:"[^"\r\n]*"|''[^''\r\n]*''|[^\s,;&\r\n"''<>\]\}]+)', $script:DiagRxI); Rep = '$1[REDACTED_TOKEN]' }

    # 3. Wi-Fi SSIDs (JSON and quoted XML-safe forms)
    @{ Rx = [regex]::new('("(?:(?:' + $script:DiagSsidKeys + '))"\s*:\s*)"[^"\r\n]*"', $script:DiagRxI); Rep = '$1"[REDACTED_SSID]"' }
    @{ Rx = [regex]::new('(\b(?:' + $script:DiagSsidKeys + ')\s*[:=]\s*)"[^"\r\n]*"', $script:DiagRxMI); Rep = '$1"[REDACTED_SSID]"' }
    @{ Rx = [regex]::new('(\b(?:' + $script:DiagSsidKeys + ')\s*[:=]\s*)''[^''\r\n]*''', $script:DiagRxMI); Rep = '$1''[REDACTED_SSID]''' }

    # 4. Media metadata titles / descriptions / queueTitle
    @{ Rx = [regex]::new('(' + $script:DiagMediaMetaKeys + '\s*[:=]\s*)"[^"\r\n]*"', $script:DiagRxMI); Rep = '$1"[REDACTED_MEDIA]"' }
    @{ Rx = [regex]::new('(' + $script:DiagMediaMetaKeys + '\s*[:=]\s*)''[^''\r\n]*''', $script:DiagRxMI); Rep = '$1''[REDACTED_MEDIA]''' }
    @{ Rx = [regex]::new('(' + $script:DiagMediaMetaKeys + '\s*[:=]\s*)(?!")(?!'')(?!\[REDACTED_)[^\r\n"<>]+', $script:DiagRxMI); Rep = '$1[REDACTED_MEDIA]' }
    @{ Rx = [regex]::new('(\bqueueTitle\s*[:=]\s*)"[^"\r\n]*"', $script:DiagRxMI); Rep = '$1"[REDACTED_MEDIA]"' }
    @{ Rx = [regex]::new('(\bqueueTitle\s*[:=]\s*)''[^''\r\n]*''', $script:DiagRxMI); Rep = '$1''[REDACTED_MEDIA]''' }
    @{ Rx = [regex]::new('(\bqueueTitle\s*[:=]\s*)(?!")(?!'')(?!\[REDACTED_)[^\r\n"<>\}]+', $script:DiagRxMI); Rep = '$1[REDACTED_MEDIA]' }
    @{ Rx = [regex]::new('(\bdescription\s*=\s*)"[^"\r\n]*"', $script:DiagRxMI); Rep = '$1"[REDACTED_MEDIA]"' }
    @{ Rx = [regex]::new('(\bdescription\s*=\s*)''[^''\r\n]*''', $script:DiagRxMI); Rep = '$1''[REDACTED_MEDIA]''' }
    @{ Rx = [regex]::new('(\bdescription\s*=\s*)(?!")(?!'')(?!\[REDACTED_)[^\r\n"<>]+', $script:DiagRxMI); Rep = '$1[REDACTED_MEDIA]' }

    # 5. GPS coordinates BEFORE phone numbers
    @{ Rx = [regex]::new('("(?:m?(?:lat(?:itude)?|lon(?:gitude)?|lng))"\s*:\s*)(?:"[-+]?\d{1,3}[.,]\d+"|[-+]?\d{1,3}[.,]\d+)', $script:DiagRxI); Rep = '$1"[REDACTED_GPS]"' }
    @{ Rx = [regex]::new('(\b(?:m?(?:lat(?:itude)?|lon(?:gitude)?|lng))\s*[:=]\s*)"[-+]?\d{1,3}[.,]\d+"', $script:DiagRxI); Rep = '$1"[REDACTED_GPS]"' }
    @{ Rx = [regex]::new('(\b(?:m?(?:lat(?:itude)?|lon(?:gitude)?|lng))\s*[:=]\s*)''[-+]?\d{1,3}[.,]\d+''', $script:DiagRxI); Rep = '$1''[REDACTED_GPS]''' }
    @{ Rx = [regex]::new('(\b(?:m?(?:lat(?:itude)?|lon(?:gitude)?|lng))\s*[:=]\s*)[-+]?\d{1,3}[.,]\d+', $script:DiagRxI); Rep = '$1[REDACTED_GPS]' }
    @{ Rx = [regex]::new('(Location\[[A-Za-z0-9_]+\s+)[-+]?\d{1,3}[.,]\d+\s*,\s*[-+]?\d{1,3}[.,]\d+', $script:DiagRxI); Rep = '$1[REDACTED_GPS]' }
    @{ Rx = [regex]::new('(?<![\d.])[-+]?(?:[1-8]?\d\.\d{3,}|90\.0{3,})\s*,\s*[-+]?(?:180\.0{3,}|(?:1[0-7]\d|[1-9]?\d)\.\d{3,})(?![\d.])', $script:DiagRxOpts); Rep = '[REDACTED_GPS]' }
    @{ Rx = [regex]::new('(?<![\d,])[-+]?(?:[1-8]?\d,\d{3,}|90,0{3,})\s*[,;]\s*[-+]?(?:180,0{3,}|(?:1[0-7]\d|[1-9]?\d),\d{3,})(?![\d,])', $script:DiagRxOpts); Rep = '[REDACTED_GPS]' }

    # 6. Emails and phone numbers (including standard Russian 8-XXX-XXX-XX-XX and 8 XXX XXX XX XX)
    @{ Rx = [regex]::new('\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b', $script:DiagRxI); Rep = '[REDACTED_EMAIL]' }
    @{ Rx = [regex]::new('(\b(?:' + $script:DiagPhoneKeys + ')\s*[:=]\s*)"[^"\r\n]*"', $script:DiagRxI); Rep = '$1"[REDACTED_PHONE]"' }
    @{ Rx = [regex]::new('(\b(?:' + $script:DiagPhoneKeys + ')\s*[:=]\s*)''[^''\r\n]*''', $script:DiagRxI); Rep = '$1''[REDACTED_PHONE]''' }
    @{ Rx = [regex]::new('(\b(?:' + $script:DiagPhoneKeys + ')\s*[:=]\s*)(?!")(?!'')(?!\[REDACTED_)[^\r\n,;\]\}"''<>]+', $script:DiagRxI); Rep = '$1[REDACTED_PHONE]' }
    @{ Rx = [regex]::new('(?<!\d)(?!\+\d{1,3}\.\d{3,}(?![\s.-]\d))(?:\+\d{1,3}[\s.-]?\(?\d{2,4}\)?[\s.-]?\d{2,4}[\s.-]?\d{2,4}(?:[\s.-]?\d{2,4})?|(?<![A-Za-z0-9])8[\s.-]?(?:\(\d{3}\)|\d{3})[\s.-]\d{3}[\s.-]\d{2}[\s.-]\d{2}(?![A-Za-z0-9])|(?<![A-Za-z0-9])8[\s.-]?\(\d{3}\)[\s.-]?\d{3}[\s.-]?\d{2}[\s.-]?\d{2}(?![A-Za-z0-9]))(?!\d)', $script:DiagRxOpts); Rep = '[REDACTED_PHONE]' }

    # 7. MAC / BSSID addresses (use hex/separator lookarounds so underscore-prefixed IDs like mac_aa-bb-cc-dd-ee-ff are redacted)
    @{ Rx = [regex]::new('(?<![0-9A-Fa-f:-])[0-9A-Fa-f]{2}(?:[:-][0-9A-Fa-f]{2}){5}(?![0-9A-Fa-f:-])', $script:DiagRxOpts); Rep = '[REDACTED_MAC]' }

    # 8. IPv4-mapped / IPv4-embedded IPv6 BEFORE generic IPv6 & IPv4
    @{ Rx = [regex]::new('(?<![A-Za-z0-9_\]\):])(?:(?:[0-9A-Fa-f]{1,4}:){6}|(?:[0-9A-Fa-f]{1,4}:){1,5}:(?:[0-9A-Fa-f]{1,4}:){0,4}|::(?:[0-9A-Fa-f]{1,4}:){0,5})(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)(?:(?>(?:%[A-Za-z0-9_-]+(?:\.[A-Za-z0-9_-]+)*))|(?!\d)(?!\.\d))', $script:DiagRxI); Rep = '[REDACTED_IPV6]' }

    # 9. Generic IPv6 addresses
    @{ Rx = [regex]::new('(?<![A-Za-z0-9_\]\):])(?:(?:[0-9A-Fa-f]{1,4}:){7}[0-9A-Fa-f]{1,4}|(?:[0-9A-Fa-f]{1,4}:){1,7}:|(?:[0-9A-Fa-f]{1,4}:){1,6}:[0-9A-Fa-f]{1,4}|(?:[0-9A-Fa-f]{1,4}:){1,5}(?::[0-9A-Fa-f]{1,4}){1,2}|(?:[0-9A-Fa-f]{1,4}:){1,4}(?::[0-9A-Fa-f]{1,4}){1,3}|(?:[0-9A-Fa-f]{1,4}:){1,3}(?::[0-9A-Fa-f]{1,4}){1,4}|(?:[0-9A-Fa-f]{1,4}:){1,2}(?::[0-9A-Fa-f]{1,4}){1,5}|[0-9A-Fa-f]{1,4}:(?::[0-9A-Fa-f]{1,4}){1,6}|:(?::[0-9A-Fa-f]{1,4}){1,7}|::)(?:(?>(?:%[A-Za-z0-9_-]+(?:\.[A-Za-z0-9_-]+)*))|(?![0-9A-Fa-f:]))', $script:DiagRxI); Rep = '[REDACTED_IPV6]' }

    # 10. IPv4 addresses (reject 5-octet chains like 1.2.3.4.5 via \d\. lookbehind / \.\d lookahead, while still catching package/class prefixes like com.node.192.168.1.42)
    @{ Rx = [regex]::new('(?<!\d)(?<!\d\.)(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)(?!\d)(?!\.\d)', $script:DiagRxOpts); Rep = '[REDACTED_IP]' }

    # 11. Unquoted multi-word Wi-Fi SSIDs
    @{ Rx = [regex]::new('(\b(?:' + $script:DiagSsidKeys + ')\s*[:=]\s*)(?!")(?!'')(?!\[REDACTED_)(?:[^\s,;\r\n"<>\]\}]+(?:[ \t]+(?![A-Za-z_][A-Za-z0-9_.-]*\s*[:=])(?!\[REDACTED_)[^\s,;\r\n"<>\]\}]+)*)', $script:DiagRxMI); Rep = '$1[REDACTED_SSID]' }
)

# PERF-011: strictly structural boolean/bounds/int attributes ONLY (NEVER skip text, content-desc, resource-id, class, package, or unknown attributes)
$script:DiagXmlBoolAttrs = [System.Collections.Generic.HashSet[string]]::new([string[]]@(
    'checkable', 'checked', 'clickable', 'enabled', 'focusable', 'focused',
    'scrollable', 'long-clickable', 'selected', 'naf', 'displayed'
), [System.StringComparer]::Ordinal)
$script:DiagXmlIntAttrs = [System.Collections.Generic.HashSet[string]]::new([string[]]@(
    'index', 'rotation'
), [System.StringComparer]::Ordinal)
$script:DiagXmlBoundsRx = [regex]::new('^\[\d+,\d+\]\[\d+,\d+\]\z', $script:DiagRxOpts)
$script:DiagXmlIntRx = [regex]::new('^\d{1,6}\z', $script:DiagRxOpts)

$script:DiagXmlSerialAttrRx = [regex]::new('^(?:ro(?:\.boot)?\.serialno|ril\.serialnumber|sys\.serialnumber|gsm\.sn1|serial|serialno|serialnumber)\z', $script:DiagRxOpts)
$script:DiagXmlTokenAttrRx = [regex]::new('^(?:(?:x[_-])?(?:access[_-]?token|refresh[_-]?token|id[_-]?token|auth[_-]?token|csrf[_-]?token|xsrf[_-]?token|api[_-]?key|session[_-]?id)|apikey|token|client[_-]?secret|secret|passwd|(?:proxy[_-])?authorization|set-cookie|cookie)\z', $script:DiagRxOpts)
$script:DiagXmlSsidAttrRx = [regex]::new('^(?:ssid|mwifissid|wifi_?ssid|current_?ssid|network_?name)\z', $script:DiagRxOpts)
$script:DiagXmlGpsAttrRx = [regex]::new('^(?:m?(?:lat(?:itude)?|lon(?:gitude)?|lng)|long)\z', $script:DiagRxOpts)
$script:DiagXmlPhoneAttrRx = [regex]::new('^(?:phone|phonenumber|tel|msisdn|line1number|callerid)\z', $script:DiagRxOpts)
$script:DiagXmlEmailAttrRx = [regex]::new('^(?:email|mail|user_?email|account_?email)\z', $script:DiagRxOpts)
$script:DiagXmlMacAttrRx = [regex]::new('^(?:bssid|mac|macaddress|bt_?mac)\z', $script:DiagRxOpts)
$script:DiagXmlMediaAttrRx = [regex]::new('^(?:queuetitle|description|android\.media\.metadata\..+)\z', $script:DiagRxOpts)

function Protect-DiagAuthCookieHeader {
    param(
        [AllowEmptyString()][AllowNull()][string]$Text,
        [switch]$InsideXmlDomValue
    )
    if ([string]::IsNullOrEmpty($Text)) {
        return ""
    }
    $hdrMatches = $script:DiagAuthCookieHdrRx.Matches($Text)
    if ($hdrMatches.Count -eq 0) {
        return $Text
    }
    $sb = New-Object System.Text.StringBuilder($Text.Length)
    $cursor = 0
    $len = $Text.Length
    foreach ($m in $hdrMatches) {
        if ($m.Index -lt $cursor) {
            continue
        }
        $valStart = $m.Index + $m.Length
        $lineEnd = $valStart
        while ($lineEnd -lt $len -and $Text[$lineEnd] -ne "`r" -and $Text[$lineEnd] -ne "`n") {
            $lineEnd++
        }

        $valEnd = $valStart
        if ($InsideXmlDomValue) {
            # Already inside a DOM-decoded XML attribute/text/comment value: XML markup has been
            # separated by XmlReader, so literal decoded '<', '>', quotes, and ';' belong to the
            # header value and MUST be redacted all the way to EOL.
            $valEnd = $lineEnd
        } else {
            $lineStart = $m.Index
            while ($lineStart -gt 0 -and $Text[$lineStart - 1] -ne "`n" -and $Text[$lineStart - 1] -ne "`r") {
                $lineStart--
            }

            # Scan the current line prefix in O(N) to determine if the header sits inside:
            # (a) an open raw XML tag attribute (<node ... attr="...), where '\' is LITERAL (never escapes '"'), OR
            # (b) a JSON / dict string (:"..., ["..., ,"...) where '\"' / "\'" escapes quotes.
            # Unquoted logcat lines without an open '<' tag NEVER treat stray earlier quotes as XML attributes.
            $inXmlTag = $false
            $hasXmlElemOnLine = $false
            $openQuote = [char]0
            $openIsXmlAttr = $false
            $i = $lineStart
            while ($i -lt $m.Index) {
                $ch = $Text[$i]
                if ($openQuote -ne [char]0) {
                    if (-not $openIsXmlAttr -and $ch -eq '\' -and ($i + 1) -lt $m.Index) {
                        $i += 2
                        continue
                    }
                    if ($ch -eq $openQuote) {
                        $openQuote = [char]0
                        $openIsXmlAttr = $false
                    }
                } else {
                    if ($ch -eq '<') {
                        if (($i + 1) -lt $m.Index -and ($Text[$i + 1] -match '[A-Za-z_/?!]')) {
                            $inXmlTag = $true
                            $hasXmlElemOnLine = $true
                        }
                    } elseif ($ch -eq '>' -and $inXmlTag) {
                        $inXmlTag = $false
                    } elseif ($ch -eq '"' -or $ch -eq "'") {
                        $p = $i - 1
                        while ($p -ge $lineStart -and ($Text[$p] -eq ' ' -or $Text[$p] -eq "`t")) {
                            $p--
                        }
                        if ($p -ge $lineStart) {
                            $prev = $Text[$p]
                            if ($inXmlTag -and $prev -eq '=') {
                                $openQuote = $ch
                                $openIsXmlAttr = $true
                            } elseif (-not $inXmlTag -and ($prev -eq ':' -or $prev -eq '[' -or $prev -eq ',')) {
                                $openQuote = $ch
                                $openIsXmlAttr = $false
                            }
                        }
                    }
                }
                $i++
            }

            if ($openQuote -ne [char]0) {
                # Inside raw XML attribute (no backslash escape) or JSON/dict string (backslash escape).
                while ($valEnd -lt $lineEnd) {
                    $ch = $Text[$valEnd]
                    if (-not $openIsXmlAttr -and $ch -eq '\' -and ($valEnd + 1) -lt $lineEnd) {
                        $valEnd += 2
                        continue
                    }
                    if ($ch -eq $openQuote) {
                        break
                    }
                    if ($openIsXmlAttr -and ($ch -eq '<' -or $ch -eq '>')) {
                        break
                    }
                    $valEnd++
                }
            } elseif ($hasXmlElemOnLine) {
                # Raw XML text content after an opened tag (e.g. <node>Cookie: a=1</node>):
                # consume to EOL, stopping only at an explicit closing XML tag '</[A-Za-z_]'.
                while ($valEnd -lt $lineEnd) {
                    if ($Text[$valEnd] -eq '<' -and ($valEnd + 2) -lt $lineEnd -and $Text[$valEnd + 1] -eq '/' -and ($Text[$valEnd + 2] -match '[A-Za-z_]')) {
                        break
                    }
                    $valEnd++
                }
            } else {
                # Plain unquoted HTTP/logcat header: redact the entire value through EOL
                # (never truncating on '<', '>', quotes, ';', or Base64 '=').
                $valEnd = $lineEnd
            }
        }

        [void]$sb.Append($Text, $cursor, $valStart - $cursor)
        [void]$sb.Append('[REDACTED_TOKEN]')
        $cursor = $valEnd
    }
    if ($cursor -lt $len) {
        [void]$sb.Append($Text, $cursor, $len - $cursor)
    }
    return $sb.ToString()
}

function Protect-DiagTextPii {
    param(
        [AllowEmptyString()][AllowNull()][string]$Text,
        [AllowEmptyString()][AllowNull()][string]$Serial = "",
        [switch]$InsideXmlDomValue
    )
    if ([string]::IsNullOrEmpty($Text)) {
        return ""
    }
    $out = $Text

    if (-not [string]::IsNullOrWhiteSpace($Serial)) {
        $trimmedSerial = $Serial.Trim()
        if ($out.IndexOf($trimmedSerial, [System.StringComparison]::OrdinalIgnoreCase) -ge 0) {
            $out = [regex]::Replace(
                $out,
                [regex]::Escape($trimmedSerial),
                '[REDACTED_SERIAL]',
                [System.Text.RegularExpressions.RegexOptions]::IgnoreCase
            )
        }
    }

    $out = Protect-DiagAuthCookieHeader -Text $out -InsideXmlDomValue:$InsideXmlDomValue

    foreach ($rule in $script:DiagPiiRules) {
        $out = $rule.Rx.Replace($out, $rule.Rep)
    }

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
    $trimmedSerial = if ([string]::IsNullOrWhiteSpace($Serial)) { "" } else { $Serial.Trim() }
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
                    $val = $attr.Value
                    if ([string]::IsNullOrEmpty($val)) { continue }
                    $aName = $attr.Name.ToLowerInvariant()
                    $hasSerialMatch = ($trimmedSerial.Length -gt 0) -and ($val.IndexOf($trimmedSerial, [System.StringComparison]::OrdinalIgnoreCase) -ge 0)

                    # PERF-011: fast-path strictly structural boolean/bounds/int attributes only when value matches exact structural grammar
                    if (-not $hasSerialMatch) {
                        if ($script:DiagXmlBoolAttrs.Contains($aName) -and ($val -ceq 'true' -or $val -ceq 'false')) {
                            continue
                        }
                        if ($aName -ceq 'bounds' -and $script:DiagXmlBoundsRx.IsMatch($val)) {
                            continue
                        }
                        if ($script:DiagXmlIntAttrs.Contains($aName) -and $script:DiagXmlIntRx.IsMatch($val)) {
                            continue
                        }
                        if ($aName -ceq 'password' -and ($val -ceq 'true' -or $val -ceq 'false')) {
                            continue
                        }
                    }

                    if ($aName -ceq 'password') {
                        if ($val -notmatch '^(?i)(?:true|false)\z') {
                            $attr.Value = '[REDACTED_TOKEN]'
                        }
                    } elseif ($script:DiagXmlSerialAttrRx.IsMatch($aName)) {
                        $attr.Value = '[REDACTED_SERIAL]'
                    } elseif ($script:DiagXmlTokenAttrRx.IsMatch($aName)) {
                        $attr.Value = '[REDACTED_TOKEN]'
                    } elseif ($script:DiagXmlSsidAttrRx.IsMatch($aName)) {
                        $attr.Value = '[REDACTED_SSID]'
                    } elseif ($script:DiagXmlGpsAttrRx.IsMatch($aName)) {
                        $attr.Value = '[REDACTED_GPS]'
                    } elseif ($script:DiagXmlPhoneAttrRx.IsMatch($aName)) {
                        $attr.Value = '[REDACTED_PHONE]'
                    } elseif ($script:DiagXmlEmailAttrRx.IsMatch($aName)) {
                        $attr.Value = '[REDACTED_EMAIL]'
                    } elseif ($script:DiagXmlMacAttrRx.IsMatch($aName)) {
                        $attr.Value = '[REDACTED_MAC]'
                    } elseif ($script:DiagXmlMediaAttrRx.IsMatch($aName)) {
                        $attr.Value = '[REDACTED_MEDIA]'
                    } else {
                        $attr.Value = Protect-DiagTextPii -Text $val -Serial $trimmedSerial -InsideXmlDomValue
                    }
                }
            }
            if ($node.NodeType -eq [System.Xml.XmlNodeType]::Text -or $node.NodeType -eq [System.Xml.XmlNodeType]::CDATA -or $node.NodeType -eq [System.Xml.XmlNodeType]::Comment) {
                if (-not [string]::IsNullOrEmpty($node.Value)) {
                    $node.Value = Protect-DiagTextPii -Text $node.Value -Serial $trimmedSerial -InsideXmlDomValue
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
