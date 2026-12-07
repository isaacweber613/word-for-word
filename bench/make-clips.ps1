# Makes the synthetic test clips for the latency bench (bench/README.md): 10 s, 1 min and 5 min of
# Windows text to speech in 16 kHz, 16-bit mono PCM, the way the microphone hands audio to the app.
# Dictation isn't one unbroken stream of words, so each clip has a short pause after every sentence,
# a longer "thinking" pause every few sentences, quiet before the first word and after the last, and
# a faint noise floor under everything (a phone microphone is never digitally silent).
#   powershell -NoProfile -File bench/make-clips.ps1
# Writes bench/clips/{clip10s,clip60s,clip300s}.pcm (gitignored) and bench/responses.json (each clip's words).
param([string]$Out = "$PSScriptRoot/clips")
$ErrorActionPreference = "Stop"
Add-Type -AssemblyName System.Speech
New-Item -ItemType Directory -Force $Out | Out-Null

# Ordinary dictation: messages, notes and an email. No names of real people or places.
$sentences = @(
  "Hi, I'm running about ten minutes late, so please start the meeting without me.",
  "Can you send me the updated numbers for the second quarter before lunch?",
  "I looked at the draft last night and I think the second section needs more detail.",
  "Let's move the call to Thursday afternoon if that works for everyone.",
  "Remind me to pick up milk, eggs, and a loaf of bread on the way home.",
  "The package arrived this morning, but one of the boxes was damaged.",
  "I'd like to book a table for four people at seven thirty on Saturday.",
  "Thanks for your help with the move, I really appreciate it.",
  "Please double check the address before you mail the invitations.",
  "We should plan to leave by eight so we don't hit the traffic.",
  "The printer on the second floor is out of toner again.",
  "Could you forward me the contract so I can read it over the weekend?",
  "I think we need to talk about the budget before we hire anyone else.",
  "The kids have a half day on Friday, so I'll need to leave early.",
  "Let me know if you want me to bring anything to the dinner.",
  "Our flight lands at six fifteen, and we'll take a cab to the hotel.",
  "The new schedule starts next week, and the first shift begins at nine.",
  "I'm not sure that number is right, can you check it against the invoice?",
  "Write down that the meeting notes are due by the end of the day.",
  "Happy birthday, I hope you have a wonderful year ahead.",
  "Sounds good, see you then.",
  "Call me when you get this."
)
$sentencePauseMs = 600
$thinkingPauseMs = 1500
$thinkingEvery = 5

function Make-Clip([string]$name, [int]$seconds, [string]$voice) {
  $synth = New-Object System.Speech.Synthesis.SpeechSynthesizer
  $synth.SelectVoice($voice)
  $fmt = New-Object System.Speech.AudioFormat.SpeechAudioFormatInfo(16000, [System.Speech.AudioFormat.AudioBitsPerSample]::Sixteen, [System.Speech.AudioFormat.AudioChannel]::Mono)
  $tmp = Join-Path $Out "$name.tts.wav"
  # Each sentence's spoken length, measured once, picks how many sentences fit.
  $lengths = @{}
  foreach ($s in $sentences) {
    $synth.SetOutputToWaveFile($tmp, $fmt); $synth.Speak($s); $synth.SetOutputToNull()
    $lengths[$s] = ((Get-Item $tmp).Length - 44) / 32
  }
  $budgetMs = ($seconds * 1000) - 1400 # quiet before (600 ms) and after (800 ms) the words, plus slack
  $text = New-Object System.Collections.Generic.List[string]
  $total = 0; $i = 0; $misses = 0
  # Sentences in order; one that no longer fits is skipped for a shorter one, so the words fill the clip.
  while ($misses -lt $sentences.Count) {
    $s = $sentences[$i % $sentences.Count]; $i++
    $n = $text.Count
    $pause = if ($n -eq 0) { 0 } elseif (($n % $thinkingEvery) -eq 0) { $thinkingPauseMs } else { $sentencePauseMs }
    if ($total + $pause + $lengths[$s] -gt $budgetMs) { $misses++; continue }
    $misses = 0; $total += $pause + $lengths[$s]; $text.Add($s)
  }
  $last = '<speak version="1.0" xmlns="http://www.w3.org/2001/10/synthesis" xml:lang="en-US">'
  for ($k = 0; $k -lt $text.Count; $k++) {
    if ($k -gt 0) {
      $pause = if (($k % $thinkingEvery) -eq 0) { $thinkingPauseMs } else { $sentencePauseMs }
      $last += "<break time=`"$($pause)ms`"/>"
    }
    $last += [System.Security.SecurityElement]::Escape($text[$k])
  }
  $last += '</speak>'
  # Speak the text that fit, then pad: 600 ms before, the rest after, to exactly $seconds.
  $synth.SetOutputToWaveFile($tmp, $fmt); $synth.SpeakSsml($last); $synth.SetOutputToNull(); $synth.Dispose()
  $pcm = Join-Path $Out "$name.pcm"
  # A faint pink-noise floor (about -55 dBFS) under the whole clip, like a quiet room through a phone microphone.
  & ffmpeg -hide_banner -loglevel error -y -i $tmp -f lavfi -i "anoisesrc=colour=pink:amplitude=0.004:sample_rate=16000:seed=7" `
    -filter_complex "[0:a]adelay=600,apad=whole_dur=$seconds[s];[1:a]atrim=duration=$seconds[n];[s][n]amix=inputs=2:duration=first:normalize=0,atrim=duration=$seconds" `
    -ac 1 -ar 16000 -f s16le $pcm
  Remove-Item $tmp
  $text -join " "
}

$voices = @{ clip10s = "Microsoft Zira Desktop"; clip60s = "Microsoft David Desktop"; clip300s = "Microsoft Zira Desktop" }
$responses = [ordered]@{}
foreach ($c in @(@("clip10s", 10), @("clip60s", 60), @("clip300s", 300))) {
  $words = Make-Clip $c[0] $c[1] $voices[$c[0]]
  $size = (Get-Item (Join-Path $Out "$($c[0]).pcm")).Length
  $responses[$c[0]] = $words
  Write-Output "$($c[0]): $($c[1]) s, $size bytes, $($words.Split(' ').Count) words"
}
# The fake server's saved answers: the words each clip speaks, as a model would write them.
[IO.File]::WriteAllText("$PSScriptRoot/responses.json", ($responses | ConvertTo-Json))
