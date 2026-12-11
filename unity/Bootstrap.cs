// Bootstrap.cs — 自举入口：不依赖场景，运行时创建登录界面与资源检查。
//
// 用法：
//   1) 新建 Unity 2022.3 工程（3D URP 或 Built-in 都行）
//   2) 把 Scripts/ 下的 UmaBundleLoader.cs / UmaAssetResolver.cs / UmaCharacterLoader.cs / Bootstrap.cs 放进 Assets/
//   3) 菜单 GameObject → Create Empty，挂上 Bootstrap；或者直接靠下面的 RuntimeInitializeOnLoadMethod 自动跑
//   4) Play
//
// 资源：把朋友下载解压出来的目录放到 /sdcard/uma/assets（Android）或
//       Application.persistentDataPath/uma/assets（其他平台），里面应有 index.json 与 3d/… atlas/… 等目录。
using System;
using System.Collections;
using System.IO;
using UnityEngine;
using UnityEngine.UI;
using UnityEngine.SceneManagement;

namespace UmaMeta
{
    public class Bootstrap : MonoBehaviour
    {
        [RuntimeInitializeOnLoadMethod(RuntimeInitializeLoadType.AfterSceneLoad)]
        static void AutoStart()
        {
            if (FindObjectOfType<Bootstrap>() != null) return;
            var go = new GameObject("UmaBootstrap");
            DontDestroyOnLoad(go);
            go.AddComponent<Bootstrap>();
        }

        // 资源根目录：Android 优先读 /sdcard/uma/assets，其他平台读 persistentDataPath
        public static string AssetRoot
        {
            get
            {
#if UNITY_ANDROID && !UNITY_EDITOR
                var ext = "/sdcard/uma/assets";
                if (Directory.Exists(ext)) return ext;
#endif
                return Path.Combine(Application.persistentDataPath, "uma", "assets");
            }
        }

        Canvas _canvas;
        Text _status;
        GameObject _loginRoot;
        Image _fade;

        void Start()
        {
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
            scaler.referenceResolution = new Vector2(1920, 1080);
            scaler.matchWidthOrHeight = 0.5f;
            go.AddComponent<GraphicRaycaster>();
        }

        static Text NewText(Transform parent, string name, string content, int size, Color color, TextAnchor anchor)
        {
            var go = new GameObject(name);
            go.transform.SetParent(parent, false);
            var t = go.AddComponent<Text>();
            t.font = Resources.GetBuiltinResource<Font>("LegacyRuntime.ttf");
            if (t.font == null) t.font = Resources.GetBuiltinResource<Font>("Arial.ttf");
            t.text = content;
            t.fontSize = size;
            t.color = color;
            t.alignment = anchor;
            t.horizontalOverflow = HorizontalWrapMode.Overflow;
            t.verticalOverflow = VerticalWrapMode.Overflow;
            var rt = go.GetComponent<RectTransform>();
            rt.anchorMin = Vector2.zero; rt.anchorMax = Vector2.one;
            rt.offsetMin = Vector2.zero; rt.offsetMax = Vector2.zero;
            return t;
        }

        void BuildLogin()
        {
            _loginRoot = new GameObject("LoginRoot");
            _loginRoot.transform.SetParent(_canvas.transform, false);
            var rt = _loginRoot.AddComponent<RectTransform>();
            rt.anchorMin = Vector2.zero; rt.anchorMax = Vector2.one;
            rt.offsetMin = Vector2.zero; rt.offsetMax = Vector2.zero;

            // 背景：深色渐变（后面可换成官方标题图/视频首帧）
            var bgGo = new GameObject("Background");
            bgGo.transform.SetParent(_loginRoot.transform, false);
            var bg = bgGo.AddComponent<Image>();
            bg.color = new Color(0.04f, 0.05f, 0.09f, 1f);
            var brt = bgGo.GetComponent<RectTransform>();
            brt.anchorMin = Vector2.zero; brt.anchorMax = Vector2.one;
            brt.offsetMin = Vector2.zero; brt.offsetMax = Vector2.zero;

            // 标题
            var title = NewText(_loginRoot.transform, "Title", "ウマ娘  Pretty Derby", 96,
                new Color(1f, 0.95f, 0.85f), TextAnchor.MiddleCenter);
            title.rectTransform.anchoredPosition = new Vector2(0, 140);
            title.rectTransform.sizeDelta = new Vector2(1400, 200);

            // 副标题
            var sub = NewText(_loginRoot.transform, "Sub", "OFFLINE EDITION", 36,
                new Color(0.7f, 0.75f, 0.85f), TextAnchor.MiddleCenter);
            sub.rectTransform.anchoredPosition = new Vector2(0, 40);

            // 闪烁的 TAP TO START
            var tap = NewText(_loginRoot.transform, "Tap", "TAP TO START", 44,
                Color.white, TextAnchor.MiddleCenter);
            tap.rectTransform.anchoredPosition = new Vector2(0, -180);
            StartCoroutine(Blink(tap));

            // 状态行
            _status = NewText(_loginRoot.transform, "Status", "", 24,
                new Color(0.6f, 0.65f, 0.72f), TextAnchor.LowerLeft);
            _status.rectTransform.offsetMin = new Vector2(40, 30);
            _status.rectTransform.offsetMax = new Vector2(-40, -30);

            // 全屏点击
            var btnGo = new GameObject("TapArea");
            btnGo.transform.SetParent(_loginRoot.transform, false);
            var btnImg = btnGo.AddComponent<Image>();
            btnImg.color = new Color(0, 0, 0, 0);
            var btn = btnGo.AddComponent<Button>();
            btn.onClick.AddListener(OnTap);
            var btnRt = btnGo.GetComponent<RectTransform>();
            btnRt.anchorMin = Vector2.zero; btnRt.anchorMax = Vector2.one;
            btnRt.offsetMin = Vector2.zero; btnRt.offsetMax = Vector2.zero;

            // 淡入淡出遮罩
            var fadeGo = new GameObject("Fade");
            fadeGo.transform.SetParent(_canvas.transform, false);
            _fade = fadeGo.AddComponent<Image>();
            _fade.color = new Color(0, 0, 0, 1f);
            _fade.raycastTarget = false;
            var frt = fadeGo.GetComponent<RectTransform>();
            frt.anchorMin = Vector2.zero; frt.anchorMax = Vector2.one;
            frt.offsetMin = Vector2.zero; frt.offsetMax = Vector2.zero;
            StartCoroutine(FadeIn());

            RefreshStatus();
        }

        IEnumerator Blink(Text t)
        {
            while (true)
            {
                float a = 0.25f + 0.75f * Mathf.Abs(Mathf.Sin(Time.time * 1.6f));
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
            string root = AssetRoot;
            var sb = new System.Text.StringBuilder();
            sb.AppendLine("资源目录: " + root);
            if (!Directory.Exists(root))
            {
                sb.AppendLine("状态: 目录不存在（把下载解压出的文件放到这里）");
            }
            else
            {
                int dirs = 0, files = 0;
                try
                {
                    dirs = Directory.GetDirectories(root).Length;
                    files = Directory.GetFiles(root, "*", SearchOption.AllDirectories).Length;
                }
                catch (Exception e) { sb.AppendLine("扫描失败: " + e.Message); }
                sb.AppendLine(string.Format("状态: {0} 个一级目录 / {1} 个文件", dirs, files));
                var idx = Path.Combine(root, "index.json");
                sb.AppendLine("index.json: " + (File.Exists(idx) ? "存在" : "缺失"));
            }
            sb.AppendLine("FPS: " + Mathf.RoundToInt(1f / Mathf.Max(1e-5f, Time.smoothDeltaTime)));
            _status.text = sb.ToString();
        }

        void Update()
        {
            if (_status != null && Time.frameCount % 30 == 0) RefreshStatus();
            if (Input.GetKeyDown(KeyCode.Escape) && !Application.isEditor) Application.Quit();
        }

        void OnTap()
        {
            StartCoroutine(EnterLobby());
        }

        IEnumerator EnterLobby()
        {
            // 淡出
            float t0 = Time.time;
            while (Time.time - t0 < 0.5f)
            {
                _fade.color = new Color(0, 0, 0, (Time.time - t0) / 0.5f);
                yield return null;
            }

            if (_status != null) _status.text = "加载中…";

            // 这里接真实流程：先加载 index.json，再加载 shader/characer bundle。
            // 现在只做一次可用性检查，避免在还没有资源时崩掉。
            string idx = Path.Combine(AssetRoot, "index.json");
            bool ready = File.Exists(idx);
            if (ready)
            {
                try
                {
                    int n = UmaMeta.Assets.UmaAssetResolver.Load(idx);
                    Debug.Log("[Bootstrap] index.json 载入 " + n + " 条");
                }
                catch (Exception e)
                {
                    Debug.LogWarning("[Bootstrap] index 载入失败: " + e.Message);
                    ready = false;
                }
            }

            yield return new WaitForSeconds(0.4f);

            if (!ready)
            {
                if (_status != null) _status.text = "缺少资源，仍进入大厅占位画面（点屏幕继续）";
                yield return new WaitForSeconds(1.5f);
            }

            // 大厅：先把登录界面隐藏，后续接 Lobby 场景
            if (_loginRoot != null) _loginRoot.SetActive(false);
            var lobby = new GameObject("LobbyRoot");
            var lc = NewText(lobby.transform, "LobbyText", "大厅（占位）\n下一步：加载 MyPageHomeTopUI 与角色", 48,
                Color.white, TextAnchor.MiddleCenter);
            lobby.transform.SetParent(_canvas.transform, false);
            lc.rectTransform.anchoredPosition = Vector2.zero;

            t0 = Time.time;
            while (Time.time - t0 < 0.5f)
            {
                _fade.color = new Color(0, 0, 0, 1f - (Time.time - t0) / 0.5f);
                yield return null;
            }
            _fade.color = new Color(0, 0, 0, 0);
        }
    }
}
