# Models downloaded by the app

`silero-vad-v6.bin`: the weights of Silero VAD v6 (https://github.com/snakers4/silero-vad), taken
from the `silero_vad_v6.onnx` that faster-whisper 1.2.1 ships, as little-endian float32 in the order
`SileroVad.Weights` reads them. The app downloads it from this folder on `main` only when
"Type while you talk" is turned on, and checks its SHA-256
(`ffa2ebcab0227dd3d8e027d0cb7505a661f58f7e062563cf05959a650db34c72`). Don't move or change it
without updating `SileroVad.kt`, or phones can't turn the setting on.

Silero VAD is under the MIT License:

Copyright (c) 2020-present Silero Team

Permission is hereby granted, free of charge, to any person obtaining a copy of this software and
associated documentation files (the "Software"), to deal in the Software without restriction,
including without limitation the rights to use, copy, modify, merge, publish, distribute,
sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all copies or
substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT
NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES
OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN
CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
