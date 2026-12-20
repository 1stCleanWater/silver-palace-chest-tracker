@echo off
rem 게임이 관리자 권한으로 돌면 이 파일도 "관리자 권한으로 실행" 해야 단축키가 먹어요.
cd /d "%~dp0"
python -m pip install -q pywebview opencv-python numpy mss keyboard pillow
start "" pythonw app.py
