// Bootstrap.cs — 自举入口：登录界面 + 资源检查 + CDN 下载 + 进大厅
//
// 场景零配置：RuntimeInitializeOnLoadMethod 自动创建，不需要手动搭场景。
// 资源不内置：首次启动检查本地 bundle，缺失则从伪装 CDN 下载。
using System;
using System.Collections;
using System.Collections.Generic;
using System.IO;
using UnityEngine;
using UnityEngine.UI;

namespace UmaMeta
{
    public class Bootstrap : MonoBehaviour
    {
        // 最小可玩资源：UI（shader/atlas/home/single）+ 角色
        static readonly string[] RequiredTags = { "android-ui-v1", "android-chara-v1" };

        [RuntimeInitializeOnLoadMethod(RuntimeInitializeLoadType.AfterSceneLoad)]
        static void AutoStart()
        {
            if (FindObjectOfType<Bootstrap>() != null) return;
            var go = new GameObject("UmaBootstrap");
            DontDestroyOnLoad(go);
            go.AddComponent<Bootstrap>();
        }

        Canvas _canvas;
        Text _status, _tapText, _progressText;
        Image _fade, _progressBar;
        GameObject _loginRoot, _lobbyRoot;
        Coroutine _blink;
        UmaCdnClient _cdn;

        void Start()
        {
            Application.targetFrameRate = 60;
            _cdn = new UmaCdnClient(root: Path.Combine(Application.persistentDataPath, "uma"));
            BuildCanvas();
            BuildLogin();
        }

        void BuildCanvas()
        {
            var go = new GameObject("UmaCanvas");
            go.transform.SetParent(transform, false);
            _canvas = go.AddComponent<Canvas>();
            _canvas.renderMode = RenderMode.ScreenSpaceOverlay;
            var scaler = go.AddComponent<CanvasScaler>();
            scaler.uiScaleMode = CanvasScaler.ScaleMode.ScaleWithScreenSize;
            scaler.referenceResolution = new Vector2(1080, 1920);
            scaler.matchWidthOrHeight = 0f;
            go.AddComponent<GraphicRaycaster>();
        }

        static Text NewText(Transform parent, string name, string content, int size, Color color, TextAnchor anchor)
        {
            var go = new GameObject(name);
            go.transform.SetParent(parent, false);
            var t = go.AddComponent<Text>();
            t.font = Resources.GetBuiltinResource<Font>("LegacyRuntime.ttf");
            if (t.font == null) t.font = Resources.GetBuiltinResource<Font>("Arial.ttf");
            t.text = content; t.fontSize = size; t.color = color; t.alignment = anchor;
            t.horizontalOverflow = HorizontalWrapMode.Overflow;
            t.verticalOverflow = VerticalWrapMode.Overflow;
            var rt = go.GetComponent<RectTransform>();
            rt.anchorMin = Vector2.zero; rt.anchorMax = Vector2.one;
            rt.offsetMin = Vector2.zero; rt.offsetMax = Vector2.zero;
            return t;
        }

        static Image NewRect(Transform parent, string name, Color color)
        {
            var go = new GameObject(name);
            go.transform.SetParent(parent, false);
            var img = go.AddComponent<Image>();
            img.color = color;
            var rt = go.GetComponent<RectTransform>();
            rt.anchorMin = Vector2.zero; rt.anchorMax = Vector2.one;
            rt.offsetMin = Vector2.zero; rt.offsetMax = Vector2.zero;
            return img;
        }

        void BuildLogin()
        {
            _loginRoot = new GameObject("LoginRoot");
            _loginRoot.transform.SetParent(_canvas.transform, false);
            var rt = _loginRoot.AddComponent<RectTransform>();
            rt.anchorMin = Vector2.zero; rt.anchorMax = Vector2.one;
            rt.offsetMin = Vector2.zero; rt.offsetMax = Vector2.zero;

            NewRect(_loginRoot.transform, "Background", new Color(0.03f, 0.04f, 0.08f));

            var title = NewText(_loginRoot.transform, "Title", "ウマ娘  Pretty Derby", 72,
                new Color(1f, 0.94f, 0.82f), TextAnchor.MiddleCenter);
            title.rectTransform.anchoredPosition = new Vector2(0, 260);

            var sub = NewText(_loginRoot.transform, "Sub", "OFFLINE EDITION", 28,
                new Color(0.6f, 0.66f, 0.78f), TextAnchor.MiddleCenter);
            sub.rectTransform.anchoredPosition = new Vector2(0, 180);

            _tapText = NewText(_loginRoot.transform, "Tap", "TAP TO START", 40,
                Color.white, TextAnchor.MiddleCenter);
            _tapText.rectTransform.anchoredPosition = new Vector2(0, -320);

            _status = NewText(_loginRoot.transform, "Status", "", 22,
                new Color(0.55f, 0.6f, 0.68f), TextAnchor.LowerLeft);
            _status.rectTransform.offsetMin = new Vector2(36, 28);
            _status.rectTransform.offsetMax = new Vector2(-36, -28);

            // 进度条（默认隐藏）
            var barBg = NewRect(_loginRoot.transform, "ProgressBg", new Color(0.12f, 0.14f, 0.18f, 0.9f));
            barBg.rectTransform.anchorMin = new Vector2(0.15f, 0.18f);
            barBg.rectTransform.anchorMax = new Vector2(0.85f, 0.18f);
            barBg.rectTransform.sizeDelta = new Vector2(0, 14);
            _progressBar = NewRect(barBg.transform, "ProgressFill", new Color(0.35f, 0.72f, 0.95f));
            _progressBar.rectTransform.anchorMin = Vector2.zero;
            _progressBar.rectTransform.anchorMax = new Vector2(0f, 1f);
            _progressBar.rectTransform.sizeDelta = Vector2.zero;
            barBg.gameObject.SetActive(false);

            _progressText = NewText(_loginRoot.transform, "ProgressText", "", 20,
                new Color(0.7f, 0.75f, 0.82f), TextAnchor.MiddleCenter);
            _progressText.rectTransform.anchoredPosition = new Vector2(0, -80);
            _progressText.gameObject.SetActive(false);

            // 全屏点击
            var tapGo = new GameObject("TapArea");
            tapGo.transform.SetParent(_loginRoot.transform, false);
            var tapImg = tapGo.AddComponent<Image>();
            tapImg.color = new Color(0, 0, 0, 0);
            var btn = tapGo.AddComponent<Button>();
            btn.onClick.AddListener(OnTap);
            var trt = tapGo.GetComponent<RectTransform>();
            trt.anchorMin = Vector2.zero; trt.anchorMax = Vector2.one;
            trt.offsetMin = Vector2.zero; trt.offsetMax = Vector2.zero;

            // 淡入遮罩
            _fade = NewRect(_canvas.transform, "Fade", Color.black);
            _fade.raycastTarget = false;
            StartCoroutine(FadeIn());
            _blink = StartCoroutine(Blink(_tapText));
            RefreshStatus();
        }

        IEnumerator Blink(Text t)
        {
            while (true)
            {
                float a = 0.2f + 0.8f * Mathf.Abs(Mathf.Sin(Time.time * 1.6f));
                t.color = new Color(1f, 1f, 1f, a);
                yield return null;
            }
        }

        IEnumerator FadeIn()
        {
            float t0 = Time.time;
            while (Time.time - t0 < 0.8f)
            {
                _fade.color = new Color(0, 0, 0, 1f - (Time.time - t0) / 0.8f);
                yield return null;
            }
            _fade.color = new Color(0, 0, 0, 0);
        }

        void RefreshStatus()
        {
            if (_status == null) return;
            var root = _cdn.BundleRoot;
            var sb = new System.Text.StringBuilder();
            if (!Directory.Exists(root))
            {
                sb.AppendLine("资源目录: " + root);
                sb.AppendLine("状态: 未安装资源（点击下载）");
            }
            else
            {
                int files = 0;
                long bytes = 0;
                try
                {
                    foreach (var f in Directory.GetFiles(root, "*", SearchOption.AllDirectories))
                    {
                        files++;
                        bytes += new FileInfo(f).Length;
                    }
                }
                catch { }
                sb.AppendLine("资源目录: " + root);
                sb.AppendLine(string.Format("状态: {0} 个文件 / {1:F1} MiB", files, bytes / 1048576f));
            }
            sb.AppendLine("FPS: " + Mathf.RoundToInt(1f / Mathf.Max(1e-5f, Time.smoothDeltaTime)));
            _status.text = sb.ToString();
        }

        void Update()
        {
            if (Time.frameCount % 30 == 0) RefreshStatus();
            if (Input.GetKeyDown(KeyCode.Escape) && !Application.isEditor) Application.Quit();
        }

        void OnTap()
        {
            if (_tapText != null) _tapText.text = "...";
            StartCoroutine(CheckThenEnter());
        }

        IEnumerator CheckThenEnter()
        {
            bool hasBundles = Directory.Exists(_cdn.BundleRoot) &&
                              Directory.GetDirectories(_cdn.BundleRoot).Length > 0;
            if (hasBundles)
            {
                yield return EnterLobby();
                yield break;
            }
            // 没资源：走下载
            yield return DownloadAll();
            yield return EnterLobby();
        }

        IEnumerator DownloadAll()
        {
            _progressBar.transform.parent.gameObject.SetActive(true);
            _progressText.gameObject.SetActive(true);
            if (_tapText != null) _tapText.text = "";

            int totalFiles = 0;
            foreach (var tag in RequiredTags)
            {
                _progressText.text = "下载 " + tag + " …";
                yield return _cdn.Sync(tag,
                    p =>
                    {
                        float frac = p.total > 0 ? (float)p.done / p.total : 0f;
                        _progressBar.rectTransform.anchorMax = new Vector2(frac, 1f);
                        _progressText.text = string.Format("{0}  {1}/{2}  {3:F0} MiB",
                            tag, p.done, p.total, p.bytes / 1048576f);
                    },
                    n => totalFiles += n);
            }

            _progressText.text = "下载完成：" + totalFiles + " 个文件";
            yield return new WaitForSeconds(0.8f);
            _progressBar.transform.parent.gameObject.SetActive(false);
            _progressText.gameObject.SetActive(false);
        }

        IEnumerator EnterLobby()
        {
            float t0 = Time.time;
            while (Time.time - t0 < 0.4f)
            {
                _fade.color = new Color(0, 0, 0, (Time.time - t0) / 0.4f);
                yield return null;
            }

            if (_blink != null) StopCoroutine(_blink);
            _loginRoot.SetActive(false);

            _lobbyRoot = new GameObject("LobbyRoot");
            _lobbyRoot.transform.SetParent(_canvas.transform, false);
            var rt = _lobbyRoot.AddComponent<RectTransform>();
            rt.anchorMin = Vector2.zero; rt.anchorMax = Vector2.one;
            rt.offsetMin = Vector2.zero; rt.offsetMax = Vector2.zero;
            NewRect(_lobbyRoot.transform, "Bg", new Color(0.06f, 0.08f, 0.12f));

            var txt = NewText(_lobbyRoot.transform, "LobbyText",
                "大厅（占位）\n下一步：加载 MyPageHomeTopUI + 角色", 40,
                Color.white, TextAnchor.MiddleCenter);

            // 尝试用已下载的资源加载 index.json
            var idx = Path.Combine(_cdn.BundleRoot, "..", "index.json");
            var alt = Path.Combine(Application.persistentDataPath, "uma", "index.json");
            string indexPath = File.Exists(idx) ? idx : (File.Exists(alt) ? alt : null);
            if (indexPath != null)
            {
                try
                {
                    int n = Assets.UmaAssetResolver.Load(indexPath);
                    txt.text = "大厅（占位）\nindex.json 载入 " + n + " 条资源\n下一步：加载角色";
                }
                catch (Exception e) { txt.text = "大厅（占位）\nindex 载入失败: " + e.Message; }
            }

            t0 = Time.time;
            while (Time.time - t0 < 0.4f)
            {
                _fade.color = new Color(0, 0, 0, 1f - (Time.time - t0) / 0.4f);
                yield return null;
            }
            _fade.color = new Color(0, 0, 0, 0);
        }
    }
}
