#!/usr/bin/env python3
"""Show the media currently reported by Zen's desktop media service."""
import json
import subprocess
import tkinter as tk


def bus(*args):
    result = subprocess.run(['busctl', '--user', '--json=short', *args], capture_output=True, text=True, timeout=2, check=True)
    value = json.loads(result.stdout)
    return value if isinstance(value, list) else value['data']


def current_track():
    for entry in bus('list'):
        name = entry['name']
        if not name.startswith('org.mpris.MediaPlayer2.') or entry.get('process') != 'zen-bin':
            continue
        path = '/org/mpris/MediaPlayer2'
        interface = 'org.mpris.MediaPlayer2.Player'
        status = bus('get-property', name, path, interface, 'PlaybackStatus')
        metadata = bus('get-property', name, path, interface, 'Metadata')
        title = metadata.get('xesam:title', {}).get('data', '')
        if title:
            artist = metadata.get('xesam:artist', {}).get('data', [])
            return status, title, ', '.join(artist), metadata.get('mpris:artUrl', {}).get('data', '')
    return None


def refresh():
    try:
        track = current_track()
        if track:
            status, title, artist, _ = track
            state_label.config(text='NOW PLAYING' if status == 'Playing' else status.upper())
            title_label.config(text=title)
            artist_label.config(text=artist)
        else:
            state_label.config(text='WAITING FOR ZEN')
            title_label.config(text='Play something in YouTube Music')
            artist_label.config(text='')
    except (subprocess.SubprocessError, OSError, ValueError, KeyError):
        state_label.config(text='UNAVAILABLE')
        title_label.config(text='Could not read Zen media')
        artist_label.config(text='')
    root.after(2000, refresh)


if __name__ == "__main__":
    root = tk.Tk()
    root.title('Now playing')
    root.geometry('440x180')
    root.configure(bg='#111112')
    root.minsize(300, 150)
    state_label = tk.Label(root, bg='#111112', fg='#ef5a00', font=('sans', 10, 'bold'), anchor='w')
    state_label.pack(fill='x', padx=24, pady=(24, 12))
    title_label = tk.Label(root, bg='#111112', fg='#f2f1ec', font=('sans', 17, 'bold'), anchor='w', wraplength=390, justify='left')
    title_label.pack(fill='x', padx=24)
    artist_label = tk.Label(root, bg='#111112', fg='#b3aea6', font=('sans', 12), anchor='w')
    artist_label.pack(fill='x', padx=24, pady=(8, 0))
    refresh()
    root.mainloop()
