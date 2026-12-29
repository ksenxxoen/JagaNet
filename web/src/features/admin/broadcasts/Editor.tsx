import { Mark, mergeAttributes, Node } from "@tiptap/core";
import Link from "@tiptap/extension-link";
import Placeholder from "@tiptap/extension-placeholder";
import Underline from "@tiptap/extension-underline";
import { EditorContent, useEditor } from "@tiptap/react";
import StarterKit from "@tiptap/starter-kit";
import {
  Bold,
  Code,
  Eraser,
  Italic,
  Link as LinkIcon,
  List,
  ListOrdered,
  Quote,
  Redo2,
  Smile,
  SquareCode,
  Strikethrough,
  Underline as UnderlineIcon,
  Undo2,
  EyeOff,
} from "lucide-react";
import { useEffect, useState, type ReactNode } from "react";
import { Button, Input } from "@/components/ui";
import { useI18n } from "@/i18n";
import { cn } from "@/lib/cn";
import { fromEditorHtml, isHttpsUrl } from "./html";
import "./editor.css";

const Spoiler = Mark.create({
  name: "spoiler",
  parseHTML() {
    return [{ tag: "tg-spoiler" }, { tag: "span.tg-spoiler" }];
  },
  renderHTML({ HTMLAttributes }) {
    return ["tg-spoiler", mergeAttributes(HTMLAttributes), 0];
  },
});

const ExpandableQuote = Node.create({
  name: "expandableQuote",
  group: "block",
  content: "block+",
  defining: true,
  parseHTML() {
    return [{ tag: "blockquote[expandable]" }];
  },
  renderHTML({ HTMLAttributes }) {
    return ["blockquote", mergeAttributes(HTMLAttributes, { expandable: "" }), 0];
  },
});

const EMOJI = ["😀", "😁", "😂", "😊", "😍", "🤝", "👍", "🔥", "🎉", "✅", "⭐", "💡", "📌", "🚀", "❤️", "🙏"];

export function BroadcastEditor({
  value,
  onChange,
  placeholder,
}: {
  value: string;
  onChange: (telegramHtml: string) => void;
  placeholder: string;
}) {
  const { t } = useI18n();
  const [linkOpen, setLinkOpen] = useState(false);
  const [linkUrl, setLinkUrl] = useState("https://");
  const [linkError, setLinkError] = useState("");
  const [emojiOpen, setEmojiOpen] = useState(false);
  const editor = useEditor({
    extensions: [
      StarterKit.configure({
        heading: false,
        bulletList: false,
        orderedList: false,
        listItem: false,
        link: false,
        underline: false,
      }),
      Underline,
      Link.configure({ openOnClick: false, autolink: true, defaultProtocol: "https" }),
      Placeholder.configure({ placeholder }),
      Spoiler,
      ExpandableQuote,
    ],
    immediatelyRender: false,
    content: value || "<p></p>",
    editorProps: {
      attributes: { role: "textbox", "aria-label": placeholder, class: "min-h-[160px]" },
      transformPastedHTML(html) {
        const box = document.createElement("div");
        box.innerHTML = html;
        return fromEditorHtml(box.innerHTML).replace(/\n/g, "<br>");
      },
      handleKeyDown(_view, event) {
        const mod = event.metaKey || event.ctrlKey;
        if (mod && event.key.toLowerCase() === "k") {
          event.preventDefault();
          openLink();
          return true;
        }
        if (mod && event.shiftKey && event.key.toLowerCase() === "x") {
          event.preventDefault();
          editor?.chain().focus().toggleStrike().run();
          return true;
        }
        return false;
      },
    },
    onUpdate: ({ editor: ed }) => onChange(fromEditorHtml(ed.getHTML())),
  });

  useEffect(() => {
    if (!editor) return;
    const current = fromEditorHtml(editor.getHTML());
    if (value && current !== value) editor.commands.setContent(value.replace(/\n/g, "<br>"));
  }, [editor, value]);

  const openLink = () => {
    const href = editor?.getAttributes("link").href as string | undefined;
    setLinkUrl(href || "https://");
    setLinkError("");
    setLinkOpen(true);
  };

  if (!editor) return null;

  const tool = (label: string, shortcut: string, active: boolean, onClick: () => void, icon: ReactNode) => (
    <button
      type="button"
      title={`${label} (${shortcut})`}
      aria-label={label}
      aria-pressed={active}
      className={cn(
        "inline-flex size-8 items-center justify-center rounded-ctl border text-ink-heading",
        active ? "border-primary bg-primary-tint" : "border-line bg-surface hover:border-line-strong",
      )}
      onClick={onClick}
    >
      {icon}
    </button>
  );

  const insertList = (numbered: boolean) => {
    const { from, to } = editor.state.selection;
    const text = editor.state.doc.textBetween(from, to, "\n") || "";
    const lines = (text || t("List item")).split("\n");
    const next = lines.map((line, i) => `${numbered ? `${i + 1}. ` : "• "}${line.replace(/^(• |\d+\. )/, "")}`).join("\n");
    editor.chain().focus().insertContent(next.replace(/\n/g, "<br>")).run();
  };

  return (
    <div className="broadcast-editor mb-3 rounded-ctl border border-line-strong bg-surface">
      <div className="flex flex-wrap gap-1 border-b border-line p-2">
        {tool(t("Bold"), "Ctrl+B", editor.isActive("bold"), () => editor.chain().focus().toggleBold().run(), <Bold className="size-4" />)}
        {tool(
          t("Italic"),
          "Ctrl+I",
          editor.isActive("italic"),
          () => editor.chain().focus().toggleItalic().run(),
          <Italic className="size-4" />,
        )}
        {tool(
          t("Underline"),
          "Ctrl+U",
          editor.isActive("underline"),
          () => editor.chain().focus().toggleUnderline().run(),
          <UnderlineIcon className="size-4" />,
        )}
        {tool(
          t("Strikethrough"),
          "Ctrl+Shift+X",
          editor.isActive("strike"),
          () => editor.chain().focus().toggleStrike().run(),
          <Strikethrough className="size-4" />,
        )}
        {tool(
          t("Spoiler"),
          "",
          editor.isActive("spoiler"),
          () => editor.chain().focus().toggleMark("spoiler").run(),
          <EyeOff className="size-4" />,
        )}
        {tool(t("Code"), "", editor.isActive("code"), () => editor.chain().focus().toggleCode().run(), <Code className="size-4" />)}
        {tool(
          t("Code block"),
          "",
          editor.isActive("codeBlock"),
          () => editor.chain().focus().toggleCodeBlock().run(),
          <SquareCode className="size-4" />,
        )}
        {tool(t("Link"), "Ctrl+K", editor.isActive("link"), openLink, <LinkIcon className="size-4" />)}
        {tool(
          t("Quote"),
          "",
          editor.isActive("blockquote"),
          () => editor.chain().focus().toggleBlockquote().run(),
          <Quote className="size-4" />,
        )}
        {tool(
          t("Expandable quote"),
          "",
          editor.isActive("expandableQuote"),
          () => editor.chain().focus().toggleWrap("expandableQuote").run(),
          <Quote className="size-4" />,
        )}
        {tool(t("Bulleted list"), "", false, () => insertList(false), <List className="size-4" />)}
        {tool(t("Numbered list"), "", false, () => insertList(true), <ListOrdered className="size-4" />)}
        {tool(
          t("Clear formatting"),
          "",
          false,
          () => editor.chain().focus().unsetAllMarks().clearNodes().run(),
          <Eraser className="size-4" />,
        )}
        {tool(t("Undo"), "Ctrl+Z", false, () => editor.chain().focus().undo().run(), <Undo2 className="size-4" />)}
        {tool(t("Redo"), "Ctrl+Y", false, () => editor.chain().focus().redo().run(), <Redo2 className="size-4" />)}
        {tool(t("Emoji"), "", emojiOpen, () => setEmojiOpen((v) => !v), <Smile className="size-4" />)}
      </div>
      {emojiOpen ? (
        <div className="flex flex-wrap gap-1 border-b border-line p-2">
          {EMOJI.map((item) => (
            <button
              key={item}
              type="button"
              className="size-8 rounded-ctl hover:bg-subtle"
              onClick={() => {
                editor.chain().focus().insertContent(item).run();
                setEmojiOpen(false);
              }}
            >
              {item}
            </button>
          ))}
        </div>
      ) : null}
      {linkOpen ? (
        <div className="border-b border-line p-3" role="dialog" aria-label={t("Link")}>
          <Input aria-label={t("Link URL")} value={linkUrl} onChange={(e) => setLinkUrl(e.target.value)} />
          {linkError ? <p className="mb-0 mt-2 text-xs text-danger-text">{linkError}</p> : null}
          <div className="mt-2 flex flex-wrap gap-2">
            <Button
              size="sm"
              onClick={() => {
                if (!isHttpsUrl(linkUrl) && !linkUrl.startsWith("http://") && !linkUrl.startsWith("tg://")) {
                  setLinkError(t("Enter a valid link"));
                  return;
                }
                editor.chain().focus().extendMarkRange("link").setLink({ href: linkUrl }).run();
                setLinkOpen(false);
              }}
            >
              {t("Save")}
            </Button>
            <Button
              size="sm"
              variant="secondary"
              onClick={() => {
                editor.chain().focus().unsetLink().run();
                setLinkOpen(false);
              }}
            >
              {t("Remove link")}
            </Button>
          </div>
        </div>
      ) : null}
      <div className="px-3 py-2.5 text-[15px] leading-[22px] text-ink-heading">
        <EditorContent editor={editor} />
      </div>
    </div>
  );
}
