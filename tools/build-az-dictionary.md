# Building the Azerbaijani dictionary

Source wordlist: `dictionaries/az.combined` (151,432 words, combined format),
generated from the Yazı compact dictionary (LocalDoc frequency MIT +
core words + 2021 orthography headwords via LocalDoc MIT packaging).
Probability `f` is mapped from Yazı frequency buckets: bucket 0 -> 30,
otherwise min(254, 30 + bucket * 32).

Encode to AOSP binary format with HeliBoard's own encoder
(`DictIO.writeBinaryDictionary`, version 202), then base64-encode the
result to `app/src/main/assets/dicts/main_az.dict.b64`. The app decodes
it on extraction (see DictionaryInfoUtils.extractAssetsDictionary).
Base64 text keeps the dictionary reviewable/pushable as a text file.
