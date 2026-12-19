import unittest
from unittest.mock import patch
from share import command, main


class CommandTest(unittest.TestCase):
    def test_blank_target_never_launches_default_mirror(self):
        for option in ('--app', '--serial'):
            for value in ('', '   '):
                with self.subTest(option=option, value=value), \
                     patch('sys.argv', ['share.py', option, value]), \
                     patch('sys.stderr'), patch('share.shutil.which', return_value='scrcpy'), \
                     patch('share.subprocess.call') as launch:
                    with self.assertRaises(SystemExit) as error:
                        main()
                    self.assertEqual(error.exception.code, 2)
                    launch.assert_not_called()

    def test_screen_uses_main_display(self):
        self.assertEqual(command(), ['scrcpy', '--window-title=OpenStream Screen',
                         '--max-size=1920', '--max-fps=30', '--video-bit-rate=8M'])

    def test_app_and_device_are_separate_arguments(self):
        self.assertEqual(command('com.example.app', 'device 1')[-4:],
                         ['--serial', 'device 1', '--new-display=1080x1920',
                          '--start-app=com.example.app'])


if __name__ == '__main__':
    unittest.main()
