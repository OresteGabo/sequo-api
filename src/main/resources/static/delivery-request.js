"use strict";

const copy = {
    fr: {
        title: "Où souhaitez-vous être livré ?",
        loading: "Ouverture de la demande…",
        requestFrom: name => `${name} vous propose une livraison Sequo.`,
        pending: "Vous avez reçu une demande de livraison Sequo.",
        intro: "Confirmez votre point de livraison et le numéro où le coursier pourra vous joindre.",
        contact: "Votre contact",
        recipient: "Votre nom",
        phone: "Téléphone pour la livraison",
        location: "Le point de rendez-vous",
        locate: "Utiliser ma position actuelle",
        locating: "Recherche de votre position…",
        located: "Position ajoutée. Utilisez un autre repère si la livraison doit se faire ailleurs.",
        locationFailed: "Impossible d’obtenir votre position. Collez le repère du lieu de livraison.",
        pin: "Lien du repère ou coordonnées",
        pinHint: "Pour un autre lieu, placez un repère dans votre appli de cartes, puis collez ses coordonnées ou son lien complet ici.",
        invalidPin: "Indiquez les coordonnées du repère, par exemple 6.178, 1.237, ou collez son lien complet.",
        outsideTogo: "Choisissez un point de livraison au Togo.",
        city: "Ville",
        area: "Quartier",
        landmark: "Repère à proximité",
        directions: "Indications pour le coursier (facultatif)",
        directionsExample: "Après le bâtiment vide, tournez à gauche. Le portail est bleu.",
        privacy: "Votre position et votre numéro serviront à cette livraison. Sequo communiquera ces informations au coursier chargé de la livraison. La personne qui a envoyé la demande pourra voir votre réponse.",
        accept: "Confirmer le point de livraison",
        decline: "Refuser la demande",
        declineConfirm: "Voulez-vous refuser cette demande de livraison ?",
        retry: "Réessayer",
        invalidPhone: "Saisissez un numéro complet, avec son indicatif si nécessaire.",
        requiredField: "Veuillez remplir ce champ.",
        sending: "Envoi de votre réponse…",
        invalidInput: "Vérifiez le point de livraison et les champs saisis, puis réessayez.",
        retryLater: "Trop de tentatives. Patientez un peu avant de réessayer.",
        loadFailed: "La demande ne se charge pas. Vérifiez votre connexion, puis réessayez.",
        replyFailed: "Impossible de confirmer la réception de votre réponse. Vérifiez votre connexion, puis réessayez.",
        missingLink: "Ouvrez le lien de livraison depuis le message que vous avez reçu.",
        unavailable: "Ce lien ne permet plus de répondre. Demandez un nouveau lien à la personne qui vous l’a envoyé.",
        READY: "Votre point de livraison a été transmis. La personne qui vous a envoyé la demande peut poursuivre sa commande.",
        DECLINED: "Vous avez refusé cette demande de livraison.",
        EXPIRED: "Cette demande a expiré. Demandez un nouveau lien à la personne qui vous l’a envoyée.",
        CANCELLED: "Cette demande de livraison a été annulée.",
        USED: "Cette demande a déjà été utilisée pour une commande.",
    },
    en: {
        title: "Where should we deliver?",
        loading: "Opening the request…",
        requestFrom: name => `${name} would like to send you a Sequo delivery.`,
        pending: "You received a Sequo delivery request.",
        intro: "Confirm the delivery spot and the number the rider can use to reach you.",
        contact: "Your contact details",
        recipient: "Your name",
        phone: "Phone number for the delivery",
        location: "Meeting point",
        locate: "Use my current location",
        locating: "Looking up your location…",
        located: "Location added. Use another pin if the delivery should go somewhere else.",
        locationFailed: "Your location could not be found. Paste a pin for the delivery spot.",
        pin: "Pin link or coordinates",
        pinHint: "For another place, drop a pin in your maps app and paste its coordinates or full link here.",
        invalidPin: "Enter the pin coordinates, such as 6.178, 1.237, or paste its full link.",
        outsideTogo: "Choose a delivery spot in Togo.",
        city: "City",
        area: "Neighbourhood",
        landmark: "Nearby landmark",
        directions: "Directions for the rider (optional)",
        directionsExample: "Turn left after the empty building. The gate is blue.",
        privacy: "Sequo will use your location and phone number for this delivery and share them with the assigned rider. The person who sent the request can see your response.",
        accept: "Confirm delivery spot",
        decline: "Decline the request",
        declineConfirm: "Do you want to decline this delivery request?",
        retry: "Try again",
        invalidPhone: "Enter a complete phone number, including the country code if needed.",
        requiredField: "Please fill in this field.",
        sending: "Sending your reply…",
        invalidInput: "Check the delivery spot and the details you entered, then try again.",
        retryLater: "Too many attempts. Wait a little before trying again.",
        loadFailed: "The request could not be loaded. Check your connection and try again.",
        replyFailed: "We could not confirm that your reply was received. Check your connection and try again.",
        missingLink: "Open the delivery link from the message you received.",
        unavailable: "This link can no longer be used to reply. Ask the sender for a new one.",
        READY: "Your delivery spot was shared. The sender can now continue with their order.",
        DECLINED: "You declined this delivery request.",
        EXPIRED: "This request expired. Ask the sender for a new link.",
        CANCELLED: "This delivery request was cancelled.",
        USED: "This request was already used for an order.",
    },
};

const form = document.getElementById("delivery-form");
const languageButton = document.getElementById("language");
const status = document.getElementById("status");
const locationStatus = document.getElementById("location-status");
const locate = document.getElementById("locate");
const retry = document.getElementById("retry");
const accept = document.getElementById("accept");
const pin = document.getElementById("pin");
const phone = document.getElementById("phone");
const directions = document.getElementById("directions");

const token = window.location.hash.slice(1);
if (window.location.hash) {
    window.history.replaceState(null, "", window.location.pathname);
}

let language = "fr";
let requesterName = "";
let pageMessage = "loading";
let pageError = false;
let locationMessage = "";
let locationError = false;
let submitting = false;
let locating = false;

function render() {
    const text = copy[language];
    document.documentElement.lang = language;
    document.title = language === "fr" ? "Livraison Sequo" : "Sequo delivery";
    languageButton.textContent = language === "fr" ? "English" : "Français";
    languageButton.lang = language === "fr" ? "en" : "fr";
    document.querySelectorAll("[data-copy]").forEach(element => {
        element.textContent = text[element.dataset.copy];
    });
    directions.placeholder = text.directionsExample;
    status.textContent = pageMessage === "pending" && requesterName ? text.requestFrom(requesterName) : text[pageMessage];
    status.classList.toggle("error", pageError);
    locationStatus.hidden = !locationMessage;
    locationStatus.textContent = locationMessage ? text[locationMessage] : "";
    locationStatus.classList.toggle("error", locationError);
    locate.disabled = submitting || locating;
    accept.disabled = submitting || locating;
}

function updateStatus(message, error = false) {
    pageMessage = message;
    pageError = error;
    render();
}

function updateLocation(message, error = false) {
    locationMessage = message;
    locationError = error;
    render();
}

const pairPattern = /^\s*(-?\d+(?:\.\d+)?)\s*[, ]\s*(-?\d+(?:\.\d+)?)\s*$/;

function coordinates(latitude, longitude) {
    const point = { latitude: Number(latitude), longitude: Number(longitude) };
    if (Math.abs(point.latitude) <= 90 && Math.abs(point.longitude) <= 180) return point;
    return null;
}

function pair(text) {
    const matches = text.match(pairPattern);
    return matches ? coordinates(matches[1], matches[2]) : null;
}

function parsePin(text) {
    const direct = pair(text);
    if (direct) return direct;

    let url;
    try {
        url = new URL(text);
    } catch {
        return null;
    }
    if (url.protocol !== "https:" && url.protocol !== "http:") return null;

    for (const key of ["ll", "query", "q"]) {
        const value = url.searchParams.get(key);
        const point = value && pair(value);
        if (point) return point;
    }
    const marker = url.pathname.match(/!3d(-?\d+\.\d+)!4d(-?\d+\.\d+)/);
    return marker ? coordinates(marker[1], marker[2]) : null;
}

function inTogoBounds(point) {
    return point.latitude >= 6.0 && point.latitude <= 11.2 && point.longitude >= -0.2 && point.longitude <= 1.9;
}

async function post(operation, body) {
    const controller = new AbortController();
    const timeout = window.setTimeout(() => controller.abort(), 15000);
    try {
        const response = await fetch(`/api/delivery-requests/link/${operation}`, {
            method: "POST",
            cache: "no-store",
            credentials: "omit",
            redirect: "error",
            referrerPolicy: "no-referrer",
            headers: { "Content-Type": "application/json", Accept: "application/json" },
            signal: controller.signal,
            body: JSON.stringify({ token, ...body }),
        });
        const request = response.ok ? await response.json() : null;
        const inputError = [400, 422].includes(response.status) ? await response.json().catch(() => null) : null;
        return { statusCode: response.status, request, inputError };
    } finally {
        window.clearTimeout(timeout);
    }
}

function showRequest(request) {
    if (request?.status === "PENDING") {
        requesterName = typeof request.requesterName === "string" ? request.requesterName : "";
        form.hidden = false;
        updateStatus("pending");
        return;
    }
    form.hidden = true;
    form.reset();
    updateLocation("");
    const terminal = ["READY", "DECLINED", "EXPIRED", "CANCELLED", "USED"].includes(request?.status);
    updateStatus(terminal ? request.status : "unavailable", !terminal);
}

async function loadRequest() {
    retry.hidden = true;
    form.hidden = true;
    if (!token) {
        updateStatus("missingLink", true);
        return;
    }
    if (!/^[A-Za-z0-9_-]{43}$/.test(token)) {
        showRequest(null);
        return;
    }
    updateStatus("loading");
    try {
        const result = await post("view");
        if (result.statusCode === 429 || result.statusCode >= 500) {
            updateStatus(result.statusCode === 429 ? "retryLater" : "loadFailed", true);
            retry.hidden = false;
            return;
        }
        showRequest(result.request);
    } catch {
        updateStatus("loadFailed", true);
        retry.hidden = false;
    }
}

function validateInput() {
    const fields = { recipientName: "recipient", city: "city", area: "area", landmark: "landmark" };
    const body = {};
    for (const [key, id] of Object.entries(fields)) {
        const field = document.getElementById(id);
        body[key] = field.value.trim();
        if (!body[key]) {
            updateStatus("requiredField", true);
            field.focus();
            return null;
        }
    }
    body.phoneNumber = phone.value.trim().replace(/[\s().-]/g, "");
    if (!/^(?:[0-9]{8}|\+[1-9][0-9]{7,14})$/.test(body.phoneNumber)) {
        updateStatus("invalidPhone", true);
        phone.focus();
        return null;
    }
    const point = parsePin(pin.value.trim());
    if (!point || !inTogoBounds(point)) {
        updateLocation(point ? "outsideTogo" : "invalidPin", true);
        pin.focus();
        return null;
    }
    return { ...body, ...point, directions: directions.value.trim() || null };
}

async function reply(decision, body) {
    if (submitting) return;
    submitting = true;
    [...form.elements].forEach(field => { field.disabled = true; });
    updateStatus("sending");
    try {
        const result = await post("reply", { decision, ...body });
        if (result.statusCode === 409) {
            await loadRequest();
        } else if (result.statusCode === 400 || result.statusCode === 422) {
            const outsideTogo = result.inputError?.code === "delivery_pin_outside_togo" ||
                result.inputError?.message === "Choose a delivery pin in Togo.";
            updateStatus(outsideTogo ? "outsideTogo" : "invalidInput", true);
            if (outsideTogo) updateLocation("outsideTogo", true);
        } else if (result.statusCode === 429) {
            updateStatus("retryLater", true);
        } else if (result.statusCode >= 500) {
            updateStatus("replyFailed", true);
        } else {
            showRequest(result.request);
        }
    } catch {
        updateStatus("replyFailed", true);
    } finally {
        submitting = false;
        [...form.elements].forEach(field => { field.disabled = false; });
        render();
    }
}

locate.addEventListener("click", () => {
    if (!navigator.geolocation) {
        updateLocation("locationFailed", true);
        return;
    }
    const startingPin = pin.value;
    locating = true;
    updateLocation("locating");
    navigator.geolocation.getCurrentPosition(({ coords }) => {
        locating = false;
        if (form.hidden || pin.value !== startingPin) {
            render();
            return;
        }
        if (!inTogoBounds(coords)) {
            updateLocation("outsideTogo", true);
            return;
        }
        pin.value = `${coords.latitude.toFixed(6)}, ${coords.longitude.toFixed(6)}`;
        updateLocation("located");
    }, () => {
        locating = false;
        if (form.hidden || pin.value !== startingPin) {
            render();
            return;
        }
        updateLocation("locationFailed", true);
    }, { enableHighAccuracy: true, timeout: 12000, maximumAge: 0 });
});

pin.addEventListener("input", () => updateLocation(""));
languageButton.addEventListener("click", () => {
    language = language === "fr" ? "en" : "fr";
    render();
});
retry.addEventListener("click", loadRequest);
form.addEventListener("submit", event => {
    event.preventDefault();
    if (locating || submitting) return;
    const body = validateInput();
    if (body) void reply("ACCEPT", body);
});
document.getElementById("decline").addEventListener("click", () => {
    if (window.confirm(copy[language].declineConfirm)) void reply("DECLINE");
});

languageButton.hidden = false;
void loadRequest();
