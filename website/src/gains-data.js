/* Measured results, copied from the pull requests that made each change.
   Arrays hold every run. Do not round or add values that were not measured. */
const pr = (n) => `https://github.com/YashasVM/OpenStream/pull/${n}`;
export const sources = { frames: pr(142), live: pr(128), dock: pr(132), reply: pr(131), torn: pr(95) };

export const scenarios = {
  clean: {
    label: "Clean Wi-Fi",
    frames: [[85, 66, 71], [0.7, 0.7, 0.7]],
    cpu: [[58, 56, 57], [30, 30, 31]],
    delay: [[536, 672, 555], [328, 344, 338]],
    silence: [[140, 115, 120], [20, 20, 20]],
    note: "0.7 is a single frame: the first one of each recording, which OBS writes twice.",
  },
  busy: {
    label: "Busy GPU",
    frames: [[805, 795, 739], [4.5, 6.7, 5.9]],
    cpu: [[93, 90, 91], [77, 75, 74]],
    delay: [[1344, 1246, 1049], [363, 350, 415]],
    silence: [[1895, 1310, 1460], [20, 20, 20]],
    note: "A second background video was playing on the same graphics chip.",
  },
  bad: {
    label: "Bad Wi-Fi",
    frames: [[265, 421, 268], [217, 196, 196]],
    cpu: [[58, 57, 56], [30, 33, 32]],
    delay: [[2149, 1981, 1595], [2113, 1490, 2055]],
    silence: [[2050, 7295, 2435], [2190, 2085, 2190]],
    note: "Packet loss and outages of up to 1.2 seconds. Software can't bring back a lost signal.",
  },
};

export const metrics = [
  { key: "cpu", label: "OBS processor use", unit: "% of one core", fmt: (v) => `${Math.round(v)}%` },
  { key: "delay", label: "Worst delay behind live", unit: "milliseconds", fmt: (v) => `${Math.round(v).toLocaleString("en")} ms` },
  { key: "silence", label: "Missing sound in 45 seconds", unit: "milliseconds", fmt: (v) => `${Math.round(v).toLocaleString("en")} ms` },
];

/* Typical delay in ms: a 60 fps phone feeding a 30 fps OBS canvas. */
export const race = [
  { label: "Clean Wi-Fi", before: [6301, 5789, 6669], after: [296, 322, 317] },
  { label: "Bad Wi-Fi", before: [3752, 4860, 4144], after: [342, 325, 325] },
];

/* Milliseconds of work for 200 dock updates. */
export const dock = [
  { label: "Live controls", before: 882.2, after: 24.7 },
  { label: "Pro controls", before: 943.6, after: 30.2 },
  { label: "No phone connected", before: 171.7, after: 16.3 },
  { label: "All cameras", before: 133.1, after: 33.2 },
  { label: "Live preview", before: 578.3, after: 451.8 },
  { label: "Recording", before: 1260.3, after: 471.6 },
];

export const torn = [
  { label: "H.264", before: 8, after: 0 },
  { label: "HEVC", before: 12, after: 0 },
];
export const reply = { before: 1027, after: 2.9 };
export const reconnects = 60;

export const mean = (runs) => runs.reduce((a, b) => a + b, 0) / runs.length;
